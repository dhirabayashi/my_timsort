package timsort

import timsort.util.OrderMode
import timsort.util.RunStack
import kotlin.math.max
import kotlin.math.min

object TimsortWithRightLeaningBinaryInsertion: Sorter {
    private const val MIN_GALLOP = 7

    private class MergeState<T>(array: Array<T>, val work: Array<T>) {
        private val array: Any = array

        /**
         * マージ先の配列。Any 型で持ち、キャストして取り出す。
         *
         * JIT（HotSpot の C2）は、Array<T> 型（Object[]）の引数の配列への代入では、配列がちょうど Object[] だと推測する。
         * Integer[] などを渡すとこの推測が外れて再コンパイルが起き、外れ方によって速さが実行ごとに変わる。
         * Any 型からのキャストでは実際の配列の型（Integer[] など）が記録され、JIT はそれを使うので推測が外れない
         */
        @Suppress("UNCHECKED_CAST")
        val a: Array<T> get() = array as Array<T>

        var minGallop = MIN_GALLOP

        // ギャロップモードのメソッドとの添字の受け渡し用
        var leftIndex = 0
        var rightIndex = 0
        var dest = 0
    }

    override fun <T> sort(a: Array<T>, fromIndex: Int, toIndex: Int, c: Comparator<in T>) {
        checkRange(fromIndex, toIndex, a.size)

        val size = toIndex - fromIndex
        if (size <= 1) {
            return
        }

        val minRun = computeMinRun(size)

        if (size <= minRun) {
            binaryInsertionSort(a, fromIndex, toIndex, c)
            return
        }

        val state = MergeState(a, a.copyOfRange(fromIndex, fromIndex + size / 2))

        val runStack = RunStack(40)

        findRunsAndMerge(a, fromIndex, toIndex, c, state, minRun, runStack)

        while (runStack.size != 1) {
            val i = runStack.lastIndex
            val fstStart = runStack.start(i - 1)
            val sndStart = runStack.start(i)
            val sndEndExclusive = runStack.endExclusive(i)

            merge(a, c, fstStart, sndStart, sndEndExclusive, state)
            runStack.mergeRight()
        }
    }

    private fun <T> binaryInsertionSort(a: Array<T>, fromIndex: Int, toIndex: Int, c: Comparator<in T>, paramStart: Int = -1) {
        var start = fromIndex + 1
        if (paramStart != -1) {
            start = paramStart
        } else {
            while (start < toIndex && c.compare(a[start - 1], a[start]) <= 0) {
                start++
            }
        }

        for (i in start until toIndex) {
            val currentValue = a[i]

            var ng = fromIndex - 1
            var ok = i

            while (ok - ng > 1) {
                // 候補が偶数個のときは右寄りの中点を選ぶ。等しいキーの後ろ（ランの末尾寄り）に入れることが多いので、
                // 重複の多い入力で比較回数が減る。
                // ng + ok + 1 は負にならないので、/ 2 でなく ushr 1 で割る。/ 2 だと負の数のための補正の命令が入り、
                // 「中点の計算 → 読み込み → 比較」とつながるループが遅くなる（軽い比較で約 1.6%）
                val mid = (ng + ok + 1) ushr 1

                if (c.compare(a[mid], currentValue) > 0) {
                    ok = mid
                } else {
                    ng = mid
                }
            }

            if (ok != i) {
                System.arraycopy(a, ok, a, ok + 1, i - ok)
                a[ok] = currentValue
            }
        }
    }

    private fun <T> findRunsAndMerge(
        a: Array<T>,
        fromIndex: Int,
        toIndex: Int,
        c: Comparator<in T>,
        state: MergeState<T>,
        minRun: Int,
        runStack: RunStack
    ) {
        var runStart = fromIndex
        while (runStart < toIndex) {
            val runEndExclusive = findRunAndConvertToAscending(a, runStart, toIndex, c, minRun)

            runStack.add(runStart, runEndExclusive)
            mergeIfNeeded(a, c, state, runStack)

            runStart = runEndExclusive
        }
    }

    /**
     * start から始まるランを見つけて昇順にし、ランの終わり（exclusive）を返す。
     * 自然なランが minRun に満たなければ、二分挿入ソートで minRun まで伸ばす
     */
    private fun <T> findRunAndConvertToAscending(a: Array<T>, start: Int, toIndex: Int, c: Comparator<in T>, minRun: Int): Int {
        val naturalEnd = findNaturalRunAndConvertToAscending(a, start, toIndex, c)
        if (naturalEnd - start >= minRun) {
            return naturalEnd
        }

        // 伸ばしたあとに昇順が続いていても、ここで止める。
        // 続きまで取り込むとランの長さが minRun からずれ、マージする 2 本の長さの釣り合いが崩れて比較回数が増える
        val forcedEnd = min(toIndex, start + minRun)
        binaryInsertionSort(a, start, forcedEnd, c, naturalEnd)
        return forcedEnd
    }

    /** start から始まる自然なラン（昇順、または狭義降順）を見つけて昇順にし、ランの終わり（exclusive）を返す */
    private fun <T> findNaturalRunAndConvertToAscending(a: Array<T>, start: Int, toIndex: Int, c: Comparator<in T>): Int {
        var mode = OrderMode.INIT

        var i = start + 1
        while (i < toIndex) {
            val compareResult = c.compare(a[i - 1], a[i])

            when (mode) {
                OrderMode.INIT -> {
                    mode = if (compareResult > 0) {
                        OrderMode.DESCENDING
                    } else {
                        OrderMode.ASCENDING
                    }
                }
                OrderMode.ASCENDING -> {
                    if (compareResult > 0) {
                        return i
                    }
                }
                OrderMode.DESCENDING -> {
                    if (compareResult <= 0) {
                        reverse(a, start, i - 1)
                        return i
                    }
                }
            }

            i++
        }

        if (mode == OrderMode.DESCENDING) {
            reverse(a, start, toIndex - 1)
        }
        return toIndex
    }

    private fun<T> mergeIfNeeded(a: Array<T>, c: Comparator<in T>, state: MergeState<T>, runStack: RunStack) {
        while (true) {
            if (runStack.size < 2) {
                return
            }

            if (runStack.size == 2) {
                val i = runStack.lastIndex
                val yLength = runStack.length(i - 1)
                val zLength = runStack.length(i)

                if (yLength <= zLength) {
                    val yStart = runStack.start(i - 1)
                    val zStart = runStack.start(i)
                    val zEndExclusive = runStack.endExclusive(i)

                    merge(a, c, yStart, zStart, zEndExclusive, state)
                    runStack.mergeRight()
                }

                return
            }

            val i = runStack.lastIndex
            val xLength = runStack.length(i - 2)
            val yLength = runStack.length(i - 1)
            val zLength = runStack.length(i)

            if (xLength > yLength + zLength && yLength > zLength
                && (runStack.size < 4 || runStack.length(i - 3) > xLength + yLength)) {
                return
            }

            val yStart = runStack.start(i - 1)

            if (xLength < zLength) {
                val xStart = runStack.start(i - 2)
                val yEndExclusive = runStack.endExclusive(i - 1)

                merge(a, c, xStart, yStart, yEndExclusive, state)
                runStack.mergeLeft()
            } else {
                val zStart = runStack.start(i)
                val zEndExclusive = runStack.endExclusive(i)

                merge(a, c, yStart, zStart, zEndExclusive, state)
                runStack.mergeRight()
            }
        }
    }

    private fun <T> swap(a: Array<T>, i: Int, j: Int) {
        val tmp = a[i]
        a[i] = a[j]
        a[j] = tmp
    }

    private fun <T> reverse(a: Array<T>, from: Int, to: Int) {
        var i = from
        var j = to

        while (i < j) {
            swap(a, i, j)
            i++
            j--
        }
    }

    private fun <T> merge(a: Array<T>, c: Comparator<in T>, leftStart: Int, rightStart: Int, end: Int, state: MergeState<T>) {
        val trimmedLeftStart = upperBound(a, leftStart, rightStart, a[rightStart], c, searchStart = leftStart)
        if (trimmedLeftStart == rightStart) {
            return
        }

        val trimmedEnd = lowerBound(a, rightStart, end, a[rightStart - 1], c, searchStart = end - 1)
        if (trimmedEnd == rightStart) {
            // 正しいComparatorなら起きない
            return
        }

        if (rightStart - trimmedLeftStart <= trimmedEnd - rightStart) {
            mergeLo(c, trimmedLeftStart, rightStart, trimmedEnd, state)
        } else {
            mergeHi(c, trimmedLeftStart, rightStart, trimmedEnd, state)
        }
    }

    private fun <T> upperBound(a: Array<T>, from: Int, to: Int, key: T, c: Comparator<in T>, searchStart: Int): Int {
        var ng: Int
        var ok: Int

        if (c.compare(a[searchStart], key) <= 0) {
            ng = searchStart
            ok = searchStart + 1
            while (ok < to && c.compare(a[ok], key) <= 0) {
                ng = ok
                val step = ok - searchStart + 1
                ok = if (to - ok <= step) to else ok + step
            }
        } else {
            ok = searchStart
            ng = searchStart - 1
            while (ng >= from && c.compare(a[ng], key) > 0) {
                ok = ng
                val step = searchStart - ng + 1
                ng = if (ng - from < step) from - 1 else ng - step
            }
        }

        while (ok - ng > 1) {
            val mid = (ng + ok) / 2

            if (c.compare(a[mid], key) > 0) {
                ok = mid
            } else {
                ng = mid
            }
        }
        return ok
    }

    private fun <T> lowerBound(a: Array<T>, from: Int, to: Int, key: T, c: Comparator<in T>, searchStart: Int): Int {
        var ng: Int
        var ok: Int

        if (c.compare(a[searchStart], key) < 0) {
            ng = searchStart
            ok = searchStart + 1
            while (ok < to && c.compare(a[ok], key) < 0) {
                ng = ok
                val step = ok - searchStart + 1
                ok = if (to - ok <= step) to else ok + step
            }
        } else {
            ok = searchStart
            ng = searchStart - 1
            while (ng >= from && c.compare(a[ng], key) >= 0) {
                ok = ng
                val step = searchStart - ng + 1
                ng = if (ng - from < step) from - 1 else ng - step
            }
        }

        while (ok - ng > 1) {
            val mid = (ng + ok) / 2

            if (c.compare(a[mid], key) >= 0) {
                ok = mid
            } else {
                ng = mid
            }
        }
        return ok
    }

    private fun <T> mergeLo(c: Comparator<in T>, leftStart: Int, rightStart: Int, end: Int, state: MergeState<T>) {
        val a = state.a
        val work = state.work
        val leftLength = rightStart - leftStart
        System.arraycopy(a, leftStart, work, 0, leftLength)

        var leftIndex = 0
        var rightIndex = rightStart
        var dest = leftStart

        // 範囲を狭める処理で既にわかっている結果
        a[dest++] = a[rightIndex++]

        var minGallop = state.minGallop
        var leftWins = 0
        var rightWins = 0

        // 範囲を狭める処理により左側の末尾が最大なのはわかっており、最後に置くので残り1個になったら抜ける
        if (leftIndex != leftLength - 1 && rightIndex != end) outer@ while (true) {
            // 通常モード。呼び出しを含まない内側のループにする
            while (true) {
                if (c.compare(work[leftIndex], a[rightIndex]) <= 0) {
                    a[dest] = work[leftIndex]
                    leftIndex++
                    leftWins++
                    rightWins = 0
                } else {
                    a[dest] = a[rightIndex]
                    rightIndex++
                    rightWins++
                    leftWins = 0
                }
                dest++

                if (leftIndex == leftLength - 1 || rightIndex == end) {
                    break@outer
                }
                if (leftWins >= minGallop || rightWins >= minGallop) {
                    break
                }
            }

            // 頻度の低いギャロップモードは別メソッドにして、通常モードのループを小さく保つ
            state.leftIndex = leftIndex
            state.rightIndex = rightIndex
            state.dest = dest
            state.minGallop = minGallop
            val finished = gallopLo(c, leftLength, end, state)
            leftIndex = state.leftIndex
            rightIndex = state.rightIndex
            dest = state.dest
            minGallop = state.minGallop
            if (finished) {
                break
            }
            leftWins = 0
            rightWins = 0
        }

        finishLo(a, work, leftIndex, rightIndex, dest, leftLength, end)
        state.minGallop = max(minGallop, 1)
    }

    /** ギャロップモード。マージが終わったら true、通常モードに戻るなら false を返す。添字は state で受け渡す */
    private fun <T> gallopLo(c: Comparator<in T>, leftLength: Int, end: Int, state: MergeState<T>): Boolean {
        val a = state.a
        val work = state.work
        var leftIndex = state.leftIndex
        var rightIndex = state.rightIndex
        var dest = state.dest
        var minGallop = state.minGallop
        var finished = true

        while (leftIndex != leftLength - 1 && rightIndex != end) {
            val leftEnd = upperBound(work, leftIndex, leftLength, a[rightIndex], c, searchStart = leftIndex)
            val leftCount = leftEnd - leftIndex
            System.arraycopy(work, leftIndex, a, dest, leftCount)
            leftIndex = leftEnd
            dest += leftCount
            if (leftIndex == leftLength) {
                // 正しいComparatorなら起きない
                throw IllegalArgumentException()
            }
            if (leftIndex == leftLength - 1) {
                break
            }

            // ギャロップが止まったので a[rightIndex] < work[leftIndex] はわかっている
            a[dest++] = a[rightIndex++]
            if (rightIndex == end) {
                break
            }

            val rightEnd = lowerBound(a, rightIndex, end, work[leftIndex], c, searchStart = rightIndex)
            val rightCount = rightEnd - rightIndex
            System.arraycopy(a, rightIndex, a, dest, rightCount)
            rightIndex = rightEnd
            dest += rightCount
            if (rightIndex == end) {
                break
            }

            // ギャロップが止まったので work[leftIndex] <= a[rightIndex] はわかっている
            a[dest++] = work[leftIndex++]
            if (leftIndex == leftLength - 1) {
                break
            }

            minGallop--
            if (leftCount < MIN_GALLOP && rightCount < MIN_GALLOP) {
                minGallop = max(minGallop, 0) + 2
                finished = false
                break
            }
        }

        state.leftIndex = leftIndex
        state.rightIndex = rightIndex
        state.dest = dest
        state.minGallop = minGallop
        return finished
    }

    /** マージの最後の片付け。1 つのマージで 1 回だけ */
    private fun <T> finishLo(a: Array<T>, work: Array<T>, leftIndex: Int, rightIndex: Int, dest: Int, leftLength: Int, end: Int) {
        if (rightIndex == end) {
            System.arraycopy(work, leftIndex, a, dest, leftLength - leftIndex)
        } else {
            System.arraycopy(a, rightIndex, a, dest, end - rightIndex)
            a[end - 1] = work[leftIndex]
        }
    }

    private fun <T> mergeHi(c: Comparator<in T>, leftStart: Int, rightStart: Int, end: Int, state: MergeState<T>) {
        val a = state.a
        val work = state.work
        val rightLength = end - rightStart
        System.arraycopy(a, rightStart, work, 0, rightLength)

        var leftIndex = rightStart - 1
        var rightIndex = rightLength - 1
        var dest = end - 1

        // 範囲を狭める処理で既にわかっている結果
        a[dest--] = a[leftIndex--]

        var minGallop = state.minGallop
        var leftWins = 0
        var rightWins = 0

        // 範囲を狭める処理により右側の先頭が最小なのはわかっており最後に置くので、残り1個になったら抜ける
        if (leftIndex >= leftStart && rightIndex != 0) outer@ while (true) {
            // 通常モード。呼び出しを含まない内側のループにする
            while (true) {
                if (c.compare(a[leftIndex], work[rightIndex]) > 0) {
                    a[dest] = a[leftIndex]
                    leftIndex--
                    leftWins++
                    rightWins = 0
                } else {
                    a[dest] = work[rightIndex]
                    rightIndex--
                    rightWins++
                    leftWins = 0
                }
                dest--

                if (leftIndex < leftStart || rightIndex == 0) {
                    break@outer
                }
                if (leftWins >= minGallop || rightWins >= minGallop) {
                    break
                }
            }

            // 頻度の低いギャロップモードは別メソッドにして、通常モードのループを小さく保つ
            state.leftIndex = leftIndex
            state.rightIndex = rightIndex
            state.dest = dest
            state.minGallop = minGallop
            val finished = gallopHi(c, leftStart, state)
            leftIndex = state.leftIndex
            rightIndex = state.rightIndex
            dest = state.dest
            minGallop = state.minGallop
            if (finished) {
                break
            }
            leftWins = 0
            rightWins = 0
        }

        finishHi(a, work, leftIndex, rightIndex, leftStart)
        state.minGallop = max(minGallop, 1)
    }

    /** ギャロップモード。マージが終わったら true、通常モードに戻るなら false を返す。添字は state で受け渡す */
    private fun <T> gallopHi(c: Comparator<in T>, leftStart: Int, state: MergeState<T>): Boolean {
        val a = state.a
        val work = state.work
        var leftIndex = state.leftIndex
        var rightIndex = state.rightIndex
        var dest = state.dest
        var minGallop = state.minGallop
        var finished = true

        while (leftIndex >= leftStart && rightIndex != 0) {
            val leftFrom = upperBound(a, leftStart, leftIndex + 1, work[rightIndex], c, searchStart = leftIndex)
            val leftCount = leftIndex + 1 - leftFrom
            System.arraycopy(a, leftFrom, a, dest - leftCount + 1, leftCount)
            leftIndex = leftFrom - 1
            dest -= leftCount
            if (leftIndex < leftStart) {
                break
            }

            // ギャロップが止まったので a[leftIndex] <= work[rightIndex] はわかっている
            a[dest--] = work[rightIndex--]
            if (rightIndex == 0) {
                break
            }

            val rightFrom = lowerBound(work, 0, rightIndex + 1, a[leftIndex], c, searchStart = rightIndex)
            val rightCount = rightIndex + 1 - rightFrom
            System.arraycopy(work, rightFrom, a, dest - rightCount + 1, rightCount)
            rightIndex = rightFrom - 1
            dest -= rightCount
            if (rightIndex < 0) {
                // 正しいComparatorなら起きない
                throw IllegalArgumentException()
            }
            if (rightIndex == 0) {
                break
            }

            // ギャロップが止まったので work[rightIndex] < a[leftIndex] はわかっている
            a[dest--] = a[leftIndex--]
            if (leftIndex < leftStart) {
                break
            }

            minGallop--
            if (leftCount < MIN_GALLOP && rightCount < MIN_GALLOP) {
                minGallop = max(minGallop, 0) + 2
                finished = false
                break
            }
        }

        state.leftIndex = leftIndex
        state.rightIndex = rightIndex
        state.dest = dest
        state.minGallop = minGallop
        return finished
    }

    /** マージの最後の片付け。1 つのマージで 1 回だけ */
    private fun <T> finishHi(a: Array<T>, work: Array<T>, leftIndex: Int, rightIndex: Int, leftStart: Int) {
        if (leftIndex < leftStart) {
            System.arraycopy(work, 0, a, leftStart, rightIndex + 1)
        } else {
            System.arraycopy(a, leftStart, a, leftStart + 1, leftIndex + 1 - leftStart)
            a[leftStart] = work[0]
        }
    }

    private fun computeMinRun(size: Int): Int {
        var n = size
        var r = 0

        while (n >= 32) {
            r = r or (n and 1)
            n = n shr 1
        }
        return n + r
    }
}
