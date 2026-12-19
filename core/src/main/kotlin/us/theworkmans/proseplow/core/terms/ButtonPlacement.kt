package us.theworkmans.proseplow.core.terms

import java.math.BigInteger
import kotlin.random.Random

/** The top left corner of a button, in the units of the area it is placed in, from the area's top left corner. */
data class ButtonPlace(val x: Int, val y: Int)

/**
 * Where the two buttons of a statement go. [height] is how tall the area has to be to hold them:
 * the area's own height, or more when they are [stacked] because the area could not hold them
 * side by side or one above the other with the margin and the gap kept, in which case the area
 * scrolls.
 */
data class ButtonPlacement(val agree: ButtonPlace, val disagree: ButtonPlace, val stacked: Boolean, val height: Int)

/**
 * The random placement of the two buttons of a statement screen, "I agree" and "I do not agree",
 * in the lower half of the screen. Both have the same size. The rules:
 *
 * - each lies wholly inside the area, at least `margin` from its edges;
 * - they never overlap, and at least `gap` of empty space separates them: their horizontal
 *   distance or their vertical distance (edge to edge) is at least `gap`;
 * - within those rules every pair of places is equally likely, so that either button can be to
 *   the left or the right of the other, above it or below it, and nothing about one screen says
 *   anything about the next.
 *
 * The draw is exact, not by trying again until a draw fits: whether two places conflict depends
 * on the horizontal and the vertical distance separately (they conflict only when both are
 * short), so the pairs that conflict are the product of the horizontal pairs that are close and
 * the vertical pairs that are close, and the pairs that fit can be counted and drawn from
 * directly. That keeps the time bounded however narrowly the area holds the two.
 *
 * When no pair of places fits, the buttons are put one above the other, `gap` apart, at the
 * horizontal middle, in random order, and [ButtonPlacement.height] says how tall the area then
 * has to be.
 */
object ButtonPlacer {
    fun place(
        areaWidth: Int,
        areaHeight: Int,
        buttonWidth: Int,
        buttonHeight: Int,
        margin: Int,
        gap: Int,
        random: Random,
    ): ButtonPlacement {
        require(areaWidth >= 0 && areaHeight >= 0 && buttonWidth >= 0 && buttonHeight >= 0 && margin >= 0 && gap >= 0)
        // The number of places along each axis: positions margin .. area - margin - button.
        val columnsLong = areaWidth.toLong() - 2L * margin - buttonWidth + 1L
        val rowsLong = areaHeight.toLong() - 2L * margin - buttonHeight + 1L
        if (columnsLong <= 0L || rowsLong <= 0L) return stacked(areaWidth, areaHeight, buttonWidth, buttonHeight, margin, gap, random)
        val columns = columnsLong.toInt()
        val rows = rowsLong.toInt()
        // Two places along an axis are far enough apart when they differ by at least this much.
        val apartX = (buttonWidth.toLong() + gap).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val apartY = (buttonHeight.toLong() + gap).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val allX = columnsLong * columnsLong
        val allY = rowsLong * rowsLong
        val farX = pairsApart(columns, apartX)
        val farY = pairsApart(rows, apartY)
        val closeX = allX - farX
        // Pairs that fit: far apart across (any vertical pair), or close across and far apart vertically.
        val acrossBig = BigInteger.valueOf(farX).multiply(BigInteger.valueOf(allY))
        val verticalBig = BigInteger.valueOf(closeX).multiply(BigInteger.valueOf(farY))
        val totalBig = acrossBig.add(verticalBig)
        if (totalBig == BigInteger.ZERO) return stacked(areaWidth, areaHeight, buttonWidth, buttonHeight, margin, gap, random)
        val pickAcross = if (totalBig <= BigInteger.valueOf(Long.MAX_VALUE)) {
            random.nextLong(totalBig.toLong()) < acrossBig.toLong()
        } else {
            drawBelow(acrossBig, totalBig, random)
        }
        val (xs, ys) = if (pickAcross) {
            drawPair(columns, apartX, far = true, random) to drawPair(rows, apartY, far = null, random)
        } else {
            drawPair(columns, apartX, far = false, random) to drawPair(rows, apartY, far = true, random)
        }
        return ButtonPlacement(
            agree = ButtonPlace(margin + xs.first, margin + ys.first),
            disagree = ButtonPlace(margin + xs.second, margin + ys.second),
            stacked = false,
            height = areaHeight,
        )
    }

    /** Exact uniform Bernoulli(numerator / denominator) draw for synthetic dimensions beyond 63-bit pair counts. */
    private fun drawBelow(numerator: BigInteger, denominator: BigInteger, random: Random): Boolean {
        val bits = denominator.bitLength()
        val byteCount = (bits + 7) / 8
        val topMask = (1 shl (bits - (byteCount - 1) * 8)) - 1
        val buf = ByteArray(byteCount)
        while (true) {
            random.nextBytes(buf)
            buf[0] = (buf[0].toInt() and topMask).toByte()
            val candidate = BigInteger(1, buf)
            if (candidate < denominator) return candidate < numerator
        }
    }

    /** One above the other, [gap] apart, centred across, in random order. */
    private fun stacked(areaWidth: Int, areaHeight: Int, buttonWidth: Int, buttonHeight: Int, margin: Int, gap: Int, random: Random): ButtonPlacement {
        val x = maxOf(margin.toLong(), (areaWidth.toLong() - buttonWidth) / 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val upper = ButtonPlace(x, margin)
        val lowerY = (margin.toLong() + buttonHeight + gap).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val lower = ButtonPlace(x, lowerY)
        val agreeOnTop = random.nextBoolean()
        val neededHeight = (2L * margin + 2L * buttonHeight + gap).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return ButtonPlacement(
            agree = if (agreeOnTop) upper else lower,
            disagree = if (agreeOnTop) lower else upper,
            stacked = true,
            height = maxOf(areaHeight, neededHeight),
        )
    }

    /** The ordered pairs of positions among [count] whose distance is at least [apart]. */
    private fun pairsApart(count: Int, apart: Int): Long {
        // For a distance d > 0 there are count - d pairs in each order.
        val from = maxOf(apart, 1)
        if (from >= count) return if (apart <= 0) count.toLong() * count else 0
        val n = (count - from).toLong()
        val apartPairs = n * (n + 1) // 2 * (1 + 2 + ... + n)
        return if (apart <= 0) apartPairs + count else apartPairs
    }

    /**
     * An ordered pair of positions among [count], drawn uniformly from those whose distance is at
     * least [apart] ([far] true), less than it ([far] false), or any ([far] null). There are
     * `count` pairs at distance 0 and `2 * (count - d)` at each distance d above it; a distance is
     * drawn by those weights, then which of its pairs.
     */
    private fun drawPair(count: Int, apart: Int, far: Boolean?, random: Random): Pair<Int, Int> {
        fun allowed(distance: Int) = when (far) {
            null -> true
            true -> distance >= apart
            false -> distance < apart
        }
        fun weight(distance: Int): Long = if (distance == 0) count.toLong() else 2L * (count - distance)
        var total = 0L
        for (distance in 0 until count) if (allowed(distance)) total += weight(distance)
        check(total > 0) { "No pair to draw from" }
        var pick = random.nextLong(total)
        for (distance in 0 until count) {
            if (!allowed(distance)) continue
            val w = weight(distance)
            if (pick >= w) {
                pick -= w
                continue
            }
            if (distance == 0) return pick.toInt() to pick.toInt()
            // The first half of the weight: the first position is the lower one; the second half: the higher.
            val lower = (pick % (count - distance)).toInt()
            return if (pick < count - distance) lower to lower + distance else lower + distance to lower
        }
        error("unreachable")
    }
}
