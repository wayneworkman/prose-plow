package us.theworkmans.proseplow.llama

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.theworkmans.proseplow.core.model.ModelCatalog
import java.io.File

/**
 * On the phone: the native libraries load, a CPU variant of the backend is chosen, and the
 * thread plan fits the processor. Needs no model.
 */
@RunWith(AndroidJUnit4::class)
class RuntimeDeviceTest {

    @Test
    fun theBackendVariantForThisProcessorIsLoaded() {
        val extracted = File(appContext.applicationInfo.nativeLibraryDir).list().orEmpty().sorted()
        val candidates = NativeRuntime.backendLibraries(appContext.applicationInfo)
        report("native library directory: ${extracted.size} extracted file(s); CPU backend candidates: ${candidates.joinToString()}")
        assertTrue("the build carries several CPU variants: $candidates", candidates.size >= 2)

        val description = NativeEngine.runtimeDescription(appContext)
        report("runtime: $description")
        assertTrue("a CPU variant library was selected: $description", description.contains("libggml-cpu-android_"))
        assertEquals("starting twice changes nothing", description, NativeEngine.runtimeDescription(appContext))
    }

    @Test
    fun theThreadPlanFitsThisProcessor() {
        val capacities = CpuSysfs().capacities()
        val plan = ThreadPlanner.plan(capacities, Runtime.getRuntime().availableProcessors())
        report("cpu_capacity: ${capacities.toSortedMap()}; ${Runtime.getRuntime().availableProcessors()} processors")
        report("thread plan: pinned to ${plan.pinnedCpus}, otherwise ${plan.unpinnedThreads} unpinned thread(s)")
        assertTrue("cpu_capacity is readable from an app on this phone", capacities.isNotEmpty())
        assertTrue(plan.unpinnedThreads >= 1)
        if (plan.pinnedCpus.isNotEmpty()) {
            assertEquals("one free-running thread fewer than big cores, and at least two", maxOf(2, plan.pinnedCpus.size - 1), plan.unpinnedThreads)
        }
    }

    @Test
    fun theBuildSaysWhichModelsItCarries() {
        val present = NativeEngine.availableModels(appContext)
        report("models present: ${present.joinToString { it.id }.ifEmpty { "none" }} (the catalogue knows ${ModelCatalog.all.joinToString { it.id }})")
        // Whatever the answer, it must be consistent with what can be located: a bundled model
        // whose file is there, and never a model that is not bundled, whatever file is there.
        for (model in ModelCatalog.all) {
            assertEquals(model.id, model.bundled && ModelFiles.locate(appContext, model) != null, model in present)
        }
    }

    /**
     * The library finds the assets of its APK and nothing else, in every build type: a file
     * placed for the tests is found by the tests' own locator only. Meaningful on a phone where
     * such a file was placed (Qwen3.5, say; see native/README.md, "On the phone"); it
     * reports which models it could check.
     */
    @Test
    fun theLibraryNeverFindsAFilePlacedInPrivateStorage() {
        val placed = ModelCatalog.all.filter { SideloadedModels.find(appContext, it) != null }
        report("files placed for the tests: ${placed.joinToString { it.id }.ifEmpty { "none" }}")
        for (model in placed) {
            assertEquals(model.id, ModelLocation.PrivateFile(checkNotNull(SideloadedModels.find(appContext, model))), locateForTests(model))
            val found = ModelFiles.locate(appContext, model)
            assertTrue("${model.id}: the library found $found", found == null || found is ModelLocation.Asset)
        }
    }

    @Test
    fun nativePbkdf2MatchesVectorAndRunsSixHundredThousandIterationsWithoutFallback() {
        var fellBack = false
        val fallback = { _: ByteArray, _: ByteArray, _: Int, _: Int ->
            fellBack = true
            ByteArray(0)
        }
        val vector = NativeEngine.pbkdf2HmacSha256(
            "password".toByteArray(Charsets.UTF_8),
            "salt".toByteArray(Charsets.UTF_8),
            4_096,
            32,
            fallback,
        )
        assertFalse("native PBKDF2 should run without falling back to JCA", fellBack)
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            vector.joinToString("") { "%02x".format(it) },
        )

        val t0 = System.nanoTime()
        val prod = NativeEngine.pbkdf2HmacSha256(
            "correct horse battery".toByteArray(Charsets.UTF_8),
            ByteArray(16) { it.toByte() },
            600_000,
            32,
            fallback,
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        report("native PBKDF2-HMAC-SHA256 (600,000 iterations): %.1f ms".format(elapsedMs))
        assertFalse(fellBack)
        assertEquals(32, prod.size)
    }
}
