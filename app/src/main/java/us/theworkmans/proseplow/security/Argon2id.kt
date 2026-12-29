package us.theworkmans.proseplow.security

/**
 * Pure-Kotlin implementation of Argon2id v1.3 (RFC 9106, `y = 2`, `v = 0x13`) over BLAKE2b
 * (RFC 7693), with zero platform dependencies and unconditional zeroing of every working buffer.
 *
 * Used as the JVM unit-test implementation and fallback when the native JNI library
 * (`pp_argon2id`) is not loaded; verified bit for bit against the RFC 9106 and RFC 7693 test
 * vectors shared with `native/tests/test_argon2id.cpp`.
 */
object Argon2id {
    const val MIN_SALT_BYTES: Int = 8
    const val MIN_TAG_BYTES: Int = 4
    const val MAX_TAG_BYTES: Int = 1024
    const val MIN_PARALLELISM: Int = 1
    const val MAX_PARALLELISM: Int = 8
    const val DEFAULT_MEMORY_KIB: Int = 262_144
    const val MAX_MEMORY_KIB: Int = 524_288
    const val DEFAULT_ITERATIONS: Int = 3
    const val DEFAULT_PARALLELISM: Int = 1

    private const val ARGON2_VERSION: Int = 0x13
    private const val ARGON2ID_TYPE: Int = 2
    private const val SYNC_POINTS: Int = 4
    private const val BLOCK_BYTES: Int = 1024
    private const val BLOCK_WORDS: Int = 128

    private val BLAKE2B_IV: LongArray = longArrayOf(
        0x6a09e667f3bcc908L,
        -0x4498517a7b3558c5L, // 0xbb67ae8584caa73bUL
        0x3c6ef372fe94f82bL,
        -0x5ab00ac5a0e2c90fL, // 0xa54ff53a5f1d36f1UL
        0x510e527fade682d1L,
        -0x64fa9773d4c193e1L, // 0x9b05688c2b3e6c1fUL
        0x1f83d9abfb41bd6bL,
        0x5be0cd19137e2179L,
    )

    private val BLAKE2B_SIGMA: Array<IntArray> = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
    )

    /**
     * Derives [lengthBytes] bytes from [password] and [salt] with Argon2id v1.3 (`v = 0x13`),
     * with no secret and no associated data. Does not modify [password] or [salt].
     */
    fun derive(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        lengthBytes: Int,
    ): ByteArray = deriveRaw(
        password = password,
        salt = salt,
        secret = null,
        associatedData = null,
        memoryKiB = memoryKiB,
        iterations = iterations,
        parallelism = parallelism,
        lengthBytes = lengthBytes,
    )

    /** Unkeyed BLAKE2b digest of [outLength] bytes (`1..64`) over [input], exposed for RFC 7693 vector tests. */
    internal fun blake2b(input: ByteArray, outLength: Int = 64): ByteArray {
        require(outLength in 1..64) { "BLAKE2b digest length must be in 1..64" }
        val ctx = Blake2bState(outLength)
        try {
            ctx.update(input, 0, input.size)
            val out = ByteArray(outLength)
            ctx.finish(out, 0)
            return out
        } finally {
            ctx.wipe()
        }
    }

    internal fun deriveRaw(
        password: ByteArray,
        salt: ByteArray,
        secret: ByteArray?,
        associatedData: ByteArray?,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        lengthBytes: Int,
    ): ByteArray {
        require(salt.size >= MIN_SALT_BYTES) { "Argon2id salt must be at least $MIN_SALT_BYTES bytes" }
        require(lengthBytes in MIN_TAG_BYTES..MAX_TAG_BYTES) { "Argon2id tag length out of range" }
        require(parallelism in MIN_PARALLELISM..MAX_PARALLELISM) { "Argon2id parallelism out of range" }
        require(iterations >= 1) { "Argon2id iterations must be at least 1" }
        require(memoryKiB in (8 * parallelism)..MAX_MEMORY_KIB) { "Argon2id memoryKiB out of range" }

        val segmentLength = memoryKiB / (parallelism * SYNC_POINTS)
        val laneLength = segmentLength * SYNC_POINTS
        val memoryBlocks = laneLength * parallelism
        require(segmentLength >= 2 && memoryBlocks >= 8 * parallelism) { "Argon2id segment length below 2" }

        val memory = LongArray(memoryBlocks * BLOCK_WORDS)
        val ctx = Blake2bState(64)
        val h0Plus = ByteArray(72)
        val blockBytes = ByteArray(BLOCK_BYTES)
        val zeroBlock = LongArray(BLOCK_WORDS)
        val inputBlock = LongArray(BLOCK_WORDS)
        val addrBlock = LongArray(BLOCK_WORDS)
        val tmpBlock = LongArray(BLOCK_WORDS)
        val workR = LongArray(BLOCK_WORDS)
        val workQ = LongArray(BLOCK_WORDS)

        try {
            ctx.reset(64)
            ctx.updateLe32(parallelism)
            ctx.updateLe32(lengthBytes)
            ctx.updateLe32(memoryKiB)
            ctx.updateLe32(iterations)
            ctx.updateLe32(ARGON2_VERSION)
            ctx.updateLe32(ARGON2ID_TYPE)
            ctx.updateLe32(password.size)
            ctx.update(password, 0, password.size)
            ctx.updateLe32(salt.size)
            ctx.update(salt, 0, salt.size)
            ctx.updateLe32(secret?.size ?: 0)
            if (secret != null && secret.isNotEmpty()) ctx.update(secret, 0, secret.size)
            ctx.updateLe32(associatedData?.size ?: 0)
            if (associatedData != null && associatedData.isNotEmpty()) ctx.update(associatedData, 0, associatedData.size)
            ctx.finish(h0Plus, 0)

            for (lane in 0 until parallelism) {
                storeLe32(h0Plus, 64, 0)
                storeLe32(h0Plus, 68, lane)
                blake2bLong(blockBytes, BLOCK_BYTES, h0Plus, h0Plus.size, ctx)
                loadBlock(memory, (lane * laneLength + 0) * BLOCK_WORDS, blockBytes)

                storeLe32(h0Plus, 64, 1)
                storeLe32(h0Plus, 68, lane)
                blake2bLong(blockBytes, BLOCK_BYTES, h0Plus, h0Plus.size, ctx)
                loadBlock(memory, (lane * laneLength + 1) * BLOCK_WORDS, blockBytes)
            }

            for (pass in 0 until iterations) {
                val xorMode = pass > 0
                for (slice in 0 until SYNC_POINTS) {
                    val dataIndependent = pass == 0 && slice < 2
                    for (lane in 0 until parallelism) {
                        val startIndex = if (pass == 0 && slice == 0) 2 else 0
                        if (dataIndependent) {
                            inputBlock.fill(0L)
                            inputBlock[0] = pass.toLong()
                            inputBlock[1] = lane.toLong()
                            inputBlock[2] = slice.toLong()
                            inputBlock[3] = memoryBlocks.toLong()
                            inputBlock[4] = iterations.toLong()
                            inputBlock[5] = ARGON2ID_TYPE.toLong()
                            inputBlock[6] = 0L
                            if (startIndex in 1 until segmentLength) {
                                generateAddresses(addrBlock, inputBlock, zeroBlock, tmpBlock, workR, workQ)
                            }
                        }

                        var curBlock = lane * laneLength + slice * segmentLength + startIndex
                        var prevBlock = if (slice == 0 && startIndex == 0) {
                            lane * laneLength + laneLength - 1
                        } else {
                            curBlock - 1
                        }

                        for (index in startIndex until segmentLength) {
                            if (dataIndependent && index % BLOCK_WORDS == 0) {
                                generateAddresses(addrBlock, inputBlock, zeroBlock, tmpBlock, workR, workQ)
                            }
                            val pseudoRand = if (dataIndependent) {
                                addrBlock[index % BLOCK_WORDS]
                            } else {
                                memory[prevBlock * BLOCK_WORDS]
                            }
                            val j1 = pseudoRand and 0xffffffffL
                            val j2 = pseudoRand ushr 32
                            val refLane = if (pass == 0 && slice == 0) lane else (j2 % parallelism.toLong()).toInt()
                            val sameLane = refLane == lane

                            val refAreaSize = if (pass == 0) {
                                when {
                                    slice == 0 -> index - 1
                                    sameLane -> slice * segmentLength + index - 1
                                    else -> slice * segmentLength - if (index == 0) 1 else 0
                                }
                            } else if (sameLane) {
                                laneLength - segmentLength + index - 1
                            } else {
                                laneLength - segmentLength - if (index == 0) 1 else 0
                            }

                            val x = (j1 * j1) ushr 32
                            val y = (refAreaSize.toLong() * x) ushr 32
                            val relPos = refAreaSize - 1 - y.toInt()
                            val startPos = if (pass == 0) {
                                0
                            } else if (slice == SYNC_POINTS - 1) {
                                0
                            } else {
                                (slice + 1) * segmentLength
                            }
                            val refColumn = (startPos + relPos) % laneLength
                            val refBlock = refLane * laneLength + refColumn

                            compressG(
                                dst = memory,
                                dstOffset = curBlock * BLOCK_WORDS,
                                x = memory,
                                xOffset = prevBlock * BLOCK_WORDS,
                                y = memory,
                                yOffset = refBlock * BLOCK_WORDS,
                                xorMode = xorMode,
                                r = workR,
                                q = workQ,
                            )

                            prevBlock = curBlock
                            curBlock++
                        }
                    }
                }
            }

            val firstLastOffset = (laneLength - 1) * BLOCK_WORDS
            for (w in 0 until BLOCK_WORDS) {
                tmpBlock[w] = memory[firstLastOffset + w]
            }
            for (lane in 1 until parallelism) {
                val laneLastOffset = (lane * laneLength + laneLength - 1) * BLOCK_WORDS
                for (w in 0 until BLOCK_WORDS) {
                    tmpBlock[w] = tmpBlock[w] xor memory[laneLastOffset + w]
                }
            }
            storeBlock(blockBytes, tmpBlock)
            val tag = ByteArray(lengthBytes)
            blake2bLong(tag, lengthBytes, blockBytes, BLOCK_BYTES, ctx)
            return tag
        } finally {
            memory.fill(0L)
            ctx.wipe()
            h0Plus.fill(0)
            blockBytes.fill(0)
            inputBlock.fill(0L)
            addrBlock.fill(0L)
            tmpBlock.fill(0L)
            workR.fill(0L)
            workQ.fill(0L)
        }
    }

    private fun generateAddresses(
        addrBlock: LongArray,
        inputBlock: LongArray,
        zeroBlock: LongArray,
        tmpBlock: LongArray,
        r: LongArray,
        q: LongArray,
    ) {
        inputBlock[6]++
        compressG(tmpBlock, 0, zeroBlock, 0, inputBlock, 0, xorMode = false, r = r, q = q)
        compressG(addrBlock, 0, zeroBlock, 0, tmpBlock, 0, xorMode = false, r = r, q = q)
    }

    private fun compressG(
        dst: LongArray,
        dstOffset: Int,
        x: LongArray,
        xOffset: Int,
        y: LongArray,
        yOffset: Int,
        xorMode: Boolean,
        r: LongArray,
        q: LongArray,
    ) {
        for (i in 0 until BLOCK_WORDS) {
            val v = x[xOffset + i] xor y[yOffset + i]
            r[i] = v
            q[i] = v
        }

        for (row in 0 until 8) {
            val base = 16 * row
            permuteP(
                q,
                base + 0, base + 1, base + 2, base + 3,
                base + 4, base + 5, base + 6, base + 7,
                base + 8, base + 9, base + 10, base + 11,
                base + 12, base + 13, base + 14, base + 15,
            )
        }

        for (col in 0 until 8) {
            val c = 2 * col
            permuteP(
                q,
                c + 0, c + 1, c + 16, c + 17,
                c + 32, c + 33, c + 48, c + 49,
                c + 64, c + 65, c + 80, c + 81,
                c + 96, c + 97, c + 112, c + 113,
            )
        }

        if (xorMode) {
            for (i in 0 until BLOCK_WORDS) {
                dst[dstOffset + i] = dst[dstOffset + i] xor (q[i] xor r[i])
            }
        } else {
            for (i in 0 until BLOCK_WORDS) {
                dst[dstOffset + i] = q[i] xor r[i]
            }
        }
    }

    private fun permuteP(
        q: LongArray,
        i0: Int, i1: Int, i2: Int, i3: Int,
        i4: Int, i5: Int, i6: Int, i7: Int,
        i8: Int, i9: Int, i10: Int, i11: Int,
        i12: Int, i13: Int, i14: Int, i15: Int,
    ) {
        gb(q, i0, i4, i8, i12)
        gb(q, i1, i5, i9, i13)
        gb(q, i2, i6, i10, i14)
        gb(q, i3, i7, i11, i15)
        gb(q, i0, i5, i10, i15)
        gb(q, i1, i6, i11, i12)
        gb(q, i2, i7, i8, i13)
        gb(q, i3, i4, i9, i14)
    }

    private fun gb(q: LongArray, aIdx: Int, bIdx: Int, cIdx: Int, dIdx: Int) {
        var a = q[aIdx]
        var b = q[bIdx]
        var c = q[cIdx]
        var d = q[dIdx]
        a = fBlaMka(a, b)
        d = rotr64(d xor a, 32)
        c = fBlaMka(c, d)
        b = rotr64(b xor c, 24)
        a = fBlaMka(a, b)
        d = rotr64(d xor a, 16)
        c = fBlaMka(c, d)
        b = rotr64(b xor c, 63)
        q[aIdx] = a
        q[bIdx] = b
        q[cIdx] = c
        q[dIdx] = d
    }

    private fun fBlaMka(x: Long, y: Long): Long {
        val m = (x and 0xffffffffL) * (y and 0xffffffffL)
        return x + y + (m shl 1)
    }

    private fun rotr64(x: Long, n: Int): Long = (x ushr n) or (x shl (64 - n))

    private fun blake2bLong(out: ByteArray, outLen: Int, input: ByteArray, inputLen: Int, ctx: Blake2bState) {
        if (outLen <= 64) {
            ctx.reset(outLen)
            ctx.updateLe32(outLen)
            ctx.update(input, 0, inputLen)
            ctx.finish(out, 0)
            return
        }
        val r = ((outLen + 31) / 32) - 2
        val vPrev = ByteArray(64)
        val vNext = ByteArray(64)
        try {
            ctx.reset(64)
            ctx.updateLe32(outLen)
            ctx.update(input, 0, inputLen)
            ctx.finish(vPrev, 0)
            vPrev.copyInto(out, destinationOffset = 0, startIndex = 0, endIndex = 32)

            for (i in 2..r) {
                ctx.reset(64)
                ctx.update(vPrev, 0, 64)
                ctx.finish(vNext, 0)
                vNext.copyInto(out, destinationOffset = 32 * (i - 1), startIndex = 0, endIndex = 32)
                vNext.copyInto(vPrev)
            }

            val rem = outLen - 32 * r
            ctx.reset(rem)
            ctx.update(vPrev, 0, 64)
            ctx.finish(out, 32 * r)
        } finally {
            vPrev.fill(0)
            vNext.fill(0)
        }
    }

    private fun loadBlock(dst: LongArray, dstWordOffset: Int, bytes: ByteArray) {
        for (i in 0 until BLOCK_WORDS) {
            dst[dstWordOffset + i] = loadLe64(bytes, 8 * i)
        }
    }

    private fun storeBlock(bytes: ByteArray, src: LongArray) {
        for (i in 0 until BLOCK_WORDS) {
            storeLe64(bytes, 8 * i, src[i])
        }
    }

    private fun loadLe64(p: ByteArray, offset: Int): Long =
        (p[offset].toLong() and 0xffL) or
            ((p[offset + 1].toLong() and 0xffL) shl 8) or
            ((p[offset + 2].toLong() and 0xffL) shl 16) or
            ((p[offset + 3].toLong() and 0xffL) shl 24) or
            ((p[offset + 4].toLong() and 0xffL) shl 32) or
            ((p[offset + 5].toLong() and 0xffL) shl 40) or
            ((p[offset + 6].toLong() and 0xffL) shl 48) or
            ((p[offset + 7].toLong() and 0xffL) shl 56)

    private fun storeLe64(p: ByteArray, offset: Int, v: Long) {
        p[offset] = v.toByte()
        p[offset + 1] = (v ushr 8).toByte()
        p[offset + 2] = (v ushr 16).toByte()
        p[offset + 3] = (v ushr 24).toByte()
        p[offset + 4] = (v ushr 32).toByte()
        p[offset + 5] = (v ushr 40).toByte()
        p[offset + 6] = (v ushr 48).toByte()
        p[offset + 7] = (v ushr 56).toByte()
    }

    private fun storeLe32(p: ByteArray, offset: Int, v: Int) {
        p[offset] = v.toByte()
        p[offset + 1] = (v ushr 8).toByte()
        p[offset + 2] = (v ushr 16).toByte()
        p[offset + 3] = (v ushr 24).toByte()
    }

    private class Blake2bState(initialOutLength: Int) {
        private val h = LongArray(8)
        private val buf = ByteArray(128)
        private val m = LongArray(16)
        private val v = LongArray(16)
        private val le32 = ByteArray(4)
        private val full = ByteArray(64)
        private var tLow: Long = 0L
        private var tHigh: Long = 0L
        private var bufLen: Int = 0
        private var outLen: Int = initialOutLength

        init {
            reset(initialOutLength)
        }

        fun reset(newOutLen: Int) {
            BLAKE2B_IV.copyInto(h)
            h[0] = h[0] xor 0x01010000L xor newOutLen.toLong()
            tLow = 0L
            tHigh = 0L
            bufLen = 0
            outLen = newOutLen
        }

        fun updateLe32(value: Int) {
            storeLe32(le32, 0, value)
            update(le32, 0, 4)
            le32.fill(0)
        }

        fun update(data: ByteArray, offset: Int, length: Int) {
            if (length == 0) return
            var pos = offset
            var rem = length
            if (bufLen == 128) {
                addCount(128L)
                compress(buf, 0, lastBlock = false)
                bufLen = 0
            }
            if (bufLen > 0) {
                val space = 128 - bufLen
                if (rem > space) {
                    data.copyInto(buf, destinationOffset = bufLen, startIndex = pos, endIndex = pos + space)
                    addCount(128L)
                    compress(buf, 0, lastBlock = false)
                    bufLen = 0
                    pos += space
                    rem -= space
                } else {
                    data.copyInto(buf, destinationOffset = bufLen, startIndex = pos, endIndex = pos + rem)
                    bufLen += rem
                    return
                }
            }
            while (rem > 128) {
                addCount(128L)
                compress(data, pos, lastBlock = false)
                pos += 128
                rem -= 128
            }
            data.copyInto(buf, destinationOffset = 0, startIndex = pos, endIndex = pos + rem)
            bufLen = rem
        }

        fun finish(out: ByteArray, outOffset: Int) {
            addCount(bufLen.toLong())
            if (bufLen < 128) {
                buf.fill(0, bufLen, 128)
            }
            compress(buf, 0, lastBlock = true)
            for (i in 0 until 8) {
                storeLe64(full, 8 * i, h[i])
            }
            full.copyInto(out, destinationOffset = outOffset, startIndex = 0, endIndex = outLen)
            full.fill(0)
            buf.fill(0)
            h.fill(0L)
        }

        fun wipe() {
            h.fill(0L)
            buf.fill(0)
            m.fill(0L)
            v.fill(0L)
            le32.fill(0)
            full.fill(0)
            tLow = 0L
            tHigh = 0L
            bufLen = 0
        }

        private fun addCount(inc: Long) {
            val next = tLow + inc
            if (java.lang.Long.compareUnsigned(next, inc) < 0) {
                tHigh++
            }
            tLow = next
        }

        private fun compress(block: ByteArray, blockOffset: Int, lastBlock: Boolean) {
            for (i in 0 until 16) {
                m[i] = loadLe64(block, blockOffset + 8 * i)
            }
            for (i in 0 until 8) {
                v[i] = h[i]
                v[i + 8] = BLAKE2B_IV[i]
            }
            v[12] = v[12] xor tLow
            v[13] = v[13] xor tHigh
            if (lastBlock) {
                v[14] = v[14].inv()
            }

            for (round in 0 until 12) {
                val s = BLAKE2B_SIGMA[round]
                blake2bG(0, 4, 8, 12, m[s[0]], m[s[1]])
                blake2bG(1, 5, 9, 13, m[s[2]], m[s[3]])
                blake2bG(2, 6, 10, 14, m[s[4]], m[s[5]])
                blake2bG(3, 7, 11, 15, m[s[6]], m[s[7]])
                blake2bG(0, 5, 10, 15, m[s[8]], m[s[9]])
                blake2bG(1, 6, 11, 12, m[s[10]], m[s[11]])
                blake2bG(2, 7, 8, 13, m[s[12]], m[s[13]])
                blake2bG(3, 4, 9, 14, m[s[14]], m[s[15]])
            }

            for (i in 0 until 8) {
                h[i] = h[i] xor v[i] xor v[i + 8]
            }
            m.fill(0L)
            v.fill(0L)
        }

        private fun blake2bG(a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
            v[a] = v[a] + v[b] + x
            v[d] = rotr64(v[d] xor v[a], 32)
            v[c] = v[c] + v[d]
            v[b] = rotr64(v[b] xor v[c], 24)
            v[a] = v[a] + v[b] + y
            v[d] = rotr64(v[d] xor v[a], 16)
            v[c] = v[c] + v[d]
            v[b] = rotr64(v[b] xor v[c], 63)
        }
    }
}
