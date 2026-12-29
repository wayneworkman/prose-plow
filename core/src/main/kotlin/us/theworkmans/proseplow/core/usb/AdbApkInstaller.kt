package us.theworkmans.proseplow.core.usb

import java.io.IOException
import java.io.InputStream

/** One local installed APK file (`base.apk` or an optional split APK) to stream to the peer. */
class ApkSlice(
    val sizeBytes: Long,
    val openStream: () -> InputStream,
) {
    init {
        require(sizeBytes > 0L) { "APK slice sizeBytes must be positive, got $sizeBytes" }
    }
}

/** Structured reason why streaming or committing an APK installation on the peer phone failed. */
enum class AdbInstallFailureReason {
    /** Peer already has the package installed with a different signing certificate. */
    SIGNATURE_CONFLICT,

    /** Peer does not have enough free storage space for the install session. */
    INSUFFICIENT_STORAGE,

    /** Peer OS version or CPU ABI does not support this APK (`arm64-v8a`, API 28+). */
    INCOMPATIBLE_DEVICE,

    /** Peer user or OS policy blocked or cancelled USB package installation. */
    REJECTED_ON_PEER,

    /** Peer did not authorise USB debugging. */
    UNAUTHORIZED,

    /** USB cable disconnected or bulk endpoint failed mid-transfer. */
    DISCONNECTED,

    /** Peer returned malformed output or violated the ADB protocol. */
    PROTOCOL_OR_IO,
}

/** Outcome of streaming and committing a Prose Plow APK installation over [AdbConnection]. */
sealed interface AdbInstallResult {
    data object Success : AdbInstallResult

    data class Failure(
        val reason: AdbInstallFailureReason,
        val detail: String? = null,
    ) : AdbInstallResult

    data object Cancelled : AdbInstallResult
}

/**
 * Streams one or more APK slices (`base.apk` plus any split APKs) directly into an Android
 * `PackageInstaller` staging session over [AdbConnection] without creating temporary duplicate
 * files under `/data/local/tmp/`:
 *
 * 1. `shell:cmd package install-create -S <totalBytes>` -> parses `[0-9]{1,10}` `<sessionId>`.
 * 2. For each slice `i`: `exec:cmd package install-write -S <sliceBytes> <sessionId> <i>_proseplow.apk -`,
 *    streaming exact `<sliceBytes>` in `<= negotiatedMaxData` `A_WRTE` packets with `A_OKAY` flow
 *    control; if any slice fails or cancels, best-effort runs
 *    `shell:cmd package install-abandon <sessionId>` so no orphan staging session stays on the
 *    recipient phone.
 * 3. `shell:cmd package install-commit <sessionId>` -> verifies `Success` or classifies the
 *    structured failure reason.
 */
object AdbApkInstaller {

    const val DEFAULT_COMMIT_TIMEOUT_MILLIS: Long = 120_000L
    const val MIN_STORAGE_ALLOC_TIMEOUT_MILLIS: Long = 60_000L

    private val SESSION_ID_REGEX = Regex("""(?m)^\s*Success:[^\r\n]*\[([0-9]{1,10})]\s*$""")
    private val FAILURE_CODE_REGEX = Regex("""INSTALL_[A-Z0-9_]+""")

    /** Streams [slices] to [connection] and commits the package installation. */
    fun install(
        connection: AdbConnection,
        slices: List<ApkSlice>,
        commitTimeoutMillis: Long = DEFAULT_COMMIT_TIMEOUT_MILLIS,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> },
        onCommitting: () -> Unit = {},
        checkCancelled: () -> Unit = {},
    ): AdbInstallResult {
        require(slices.isNotEmpty()) { "At least one APK slice is required" }
        val totalBytes = slices.sumOf { it.sizeBytes }
        require(totalBytes > 0L) { "Total APK size must be positive" }

        var sessionId: String? = null
        var commitIssued = false
        return try {
            checkCancelled()
            val createTimeoutMillis = maxOf(
                connection.defaultPacketTimeoutMillis(),
                MIN_STORAGE_ALLOC_TIMEOUT_MILLIS,
            )
            val createOutput = connection.runShellCommand(
                command = "cmd package install-create -S $totalBytes",
                timeoutMillis = createTimeoutMillis,
                checkCancelled = checkCancelled,
            )
            if (containsFailureLine(createOutput)) {
                return classifyCommandFailure(createOutput)
            }
            val parsedId = parseSessionId(createOutput)
                ?: return AdbInstallResult.Failure(
                    reason = AdbInstallFailureReason.PROTOCOL_OR_IO,
                    detail = sanitizeSummary(createOutput),
                )
            sessionId = parsedId

            val chunkSize = connection.negotiatedMaxData
            val buffer = ByteArray(chunkSize)
            var totalSent = 0L
            onProgress(0L, totalBytes)

            for ((index, slice) in slices.withIndex()) {
                checkCancelled()
                val writeCmd = "exec:cmd package install-write -S ${slice.sizeBytes} $parsedId ${index}_proseplow.apk -"
                val writeOutput = try {
                    connection.openStream(writeCmd, checkCancelled = checkCancelled).use { stream ->
                        var sliceSent = 0L
                        slice.openStream().use { input ->
                            while (sliceSent < slice.sizeBytes) {
                                checkCancelled()
                                val want = minOf(buffer.size.toLong(), slice.sizeBytes - sliceSent).toInt()
                                val read = input.read(buffer, 0, want)
                                if (read < 0) {
                                    throw IOException(
                                        "Local APK slice $index ended early at $sliceSent of ${slice.sizeBytes} bytes",
                                    )
                                }
                                if (read == 0) continue
                                stream.writeAll(
                                    buffer = buffer,
                                    offset = 0,
                                    length = read,
                                    checkCancelled = checkCancelled,
                                )
                                sliceSent += read
                                totalSent += read
                                onProgress(totalSent, totalBytes)
                            }
                            if (input.read() >= 0) {
                                throw IOException("Local APK slice $index exceeded expected ${slice.sizeBytes} bytes")
                            }
                        }
                        stream.readAllTextUntilClose(
                            timeoutMillis = commitTimeoutMillis,
                            checkCancelled = checkCancelled,
                        )
                    }
                } catch (e: AdbStreamClosedException) {
                    if (e.remoteOutput.isNotBlank()) {
                        return classifyCommandFailure(e.remoteOutput)
                    }
                    throw e
                }

                if (!hasSuccessLine(writeOutput) || containsFailureLine(writeOutput)) {
                    return classifyCommandFailure(writeOutput)
                }
            }

            checkCancelled()
            onCommitting()
            commitIssued = true
            val commitOutput = connection.runShellCommand(
                command = "cmd package install-commit $parsedId",
                timeoutMillis = commitTimeoutMillis,
                checkCancelled = checkCancelled,
            )
            if (hasSuccessLine(commitOutput) && !containsFailureLine(commitOutput)) {
                AdbInstallResult.Success
            } else {
                classifyCommandFailure(commitOutput)
            }
        } catch (_: AdbCancelledException) {
            AdbInstallResult.Cancelled
        } catch (e: AdbUnauthorizedException) {
            AdbInstallResult.Failure(AdbInstallFailureReason.UNAUTHORIZED, e.message)
        } catch (e: AdbDisconnectedException) {
            AdbInstallResult.Failure(AdbInstallFailureReason.DISCONNECTED, e.message)
        } catch (e: IOException) {
            AdbInstallResult.Failure(AdbInstallFailureReason.PROTOCOL_OR_IO, e.javaClass.simpleName)
        } finally {
            val activeSession = sessionId
            if (activeSession != null && !commitIssued) {
                abandonQuietly(connection, activeSession)
            }
        }
    }

    internal fun parseSessionId(output: String): String? =
        SESSION_ID_REGEX.find(output)?.groupValues?.get(1)

    private fun hasSuccessLine(output: String): Boolean =
        output.lineSequence().any { it.trim().startsWith("Success") }

    private fun containsFailureLine(output: String): Boolean =
        output.lineSequence().any { line ->
            val trimmed = line.trim()
            trimmed.startsWith("Failure") || trimmed.startsWith("Error:")
        }

    private fun classifyCommandFailure(output: String): AdbInstallResult.Failure {
        val code = FAILURE_CODE_REGEX.find(output)?.value
        val reason = when (code) {
            "INSTALL_FAILED_UPDATE_INCOMPATIBLE",
            "INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES",
            "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE",
            "INSTALL_FAILED_VERSION_DOWNGRADE",
            -> AdbInstallFailureReason.SIGNATURE_CONFLICT
            "INSTALL_FAILED_INSUFFICIENT_STORAGE" -> AdbInstallFailureReason.INSUFFICIENT_STORAGE
            "INSTALL_FAILED_OLDER_SDK",
            "INSTALL_FAILED_CPU_ABI_INCOMPATIBLE",
            "INSTALL_FAILED_NO_MATCHING_ABIS",
            "INSTALL_FAILED_NEWER_SDK",
            -> AdbInstallFailureReason.INCOMPATIBLE_DEVICE
            "INSTALL_FAILED_USER_RESTRICTED",
            "INSTALL_FAILED_ABORTED",
            "INSTALL_CANCELED_BY_USER",
            "INSTALL_FAILED_VERIFICATION_FAILURE",
            -> AdbInstallFailureReason.REJECTED_ON_PEER
            else -> when {
                output.contains("UPDATE_INCOMPATIBLE", ignoreCase = true) ||
                    output.contains("signatures do not match", ignoreCase = true) ->
                    AdbInstallFailureReason.SIGNATURE_CONFLICT
                output.contains("INSUFFICIENT_STORAGE", ignoreCase = true) ||
                    output.contains("not enough space", ignoreCase = true) ->
                    AdbInstallFailureReason.INSUFFICIENT_STORAGE
                output.contains("USER_RESTRICTED", ignoreCase = true) ||
                    output.contains("Install canceled", ignoreCase = true) ||
                    output.contains("Install cancelled", ignoreCase = true) ->
                    AdbInstallFailureReason.REJECTED_ON_PEER
                else -> AdbInstallFailureReason.PROTOCOL_OR_IO
            }
        }
        return AdbInstallResult.Failure(reason, code ?: sanitizeSummary(output))
    }

    private fun sanitizeSummary(raw: String): String? =
        raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.filter { it.code in 0x20..0x7E }
            ?.take(120)
            ?.ifEmpty { null }

    private fun abandonQuietly(connection: AdbConnection, sessionId: String) {
        try {
            connection.runShellCommand(
                command = "cmd package install-abandon $sessionId",
                timeoutMillis = 3_000L,
            )
        } catch (_: IOException) {
            // Best-effort cleanup when the USB link is still alive.
        }
    }
}
