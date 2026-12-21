package me.timschneeberger.rootlessjamesdsp.utils

import kotlin.math.roundToInt

/**
 * Pure Kotlin stability & buffer advisor for TarnDSP (zero Android dependencies for fast JVM tests).
 * Turns real playback measurements into warm, plain-English recommendations tailored to how the
 * listener actually uses their phone.
 */
object AudioStabilityAdvisor {

    enum class UsageScenario {
        POCKET_SCREEN_OFF,
        EVERYDAY_SCROLLING,
        GAMING_HEAVY,
    }

    enum class OutputRouteType {
        BLUETOOTH,
        BLUETOOTH_LE,
        WIRED_OR_USB,
        SPEAKER,
        OTHER,
    }

    /**
     * Zero-allocation O(1) fixed-bin load histogram covering 0%..210%+ DSP load.
     *  - Bins 0..199: 0.5% resolution over [0%, 100%)
     *  - Bins 200..254: 2.0% resolution over [100%, 210%)
     *  - Bin 255: overflow (>= 210%)
     * Keeps exact [maxLoadPct] and [sampleCount] so early CPU spikes are never overwritten
     * even on small buffers (128-512 samples) over a full 30-second test.
     */
    class LoadHistogram {
        private val bins = IntArray(BIN_COUNT)

        @Volatile var sampleCount: Int = 0
            private set

        @Volatile var maxLoadPct: Float = 0f
            private set

        fun reset() {
            bins.fill(0)
            sampleCount = 0
            maxLoadPct = 0f
        }

        fun record(loadPct: Float) {
            val safe = if (loadPct.isFinite() && loadPct >= 0f) loadPct else 0f
            val idx = binIndexFor(safe)
            bins[idx] = bins[idx] + 1
            sampleCount += 1
            if (safe > maxLoadPct) {
                maxLoadPct = safe
            }
        }

        fun percentile(p: Float): Float {
            val total = sampleCount
            if (total <= 0) return 0f
            val targetRank = ((total - 1) * p.coerceIn(0f, 1f)).toInt().coerceIn(0, total - 1)
            var cumulative = 0
            for (i in 0 until BIN_COUNT) {
                cumulative += bins[i]
                if (cumulative > targetRank) {
                    return minOf(binLowerBound(i), maxLoadPct)
                }
            }
            return maxLoadPct
        }

        companion object {
            const val BIN_COUNT = 256
            private const val FINE_BINS = 200 // 0.5% steps over [0, 100)

            fun binIndexFor(pct: Float): Int = when {
                pct <= 0f -> 0
                pct < 100f -> (pct * 2f).toInt().coerceIn(0, FINE_BINS - 1)
                else -> (FINE_BINS + ((pct - 100f) * 0.5f).toInt()).coerceIn(FINE_BINS, BIN_COUNT - 1)
            }

            fun binLowerBound(bin: Int): Float = when {
                bin < FINE_BINS -> bin * 0.5f
                else -> 100f + (bin - FINE_BINS) * 2f
            }
        }
    }

    enum class VerdictSeverity {
        EXCELLENT,
        GOOD,
        TIGHT,
        WARNING,
        INSUFFICIENT_AUDIO,
    }

    data class StabilitySampleReport(
        val scenario: UsageScenario,
        val route: OutputRouteType,
        val currentBufferSamples: Int,
        val sampleRate: Int,
        val durationSec: Int,
        val activeBlocks: Int,
        val silentBlocks: Int,
        val underrunDelta: Int,
        val p50LoadPct: Float,
        val p99LoadPct: Float,
        val maxLoadPct: Float,
        val convolverActive: Boolean,
    )

    data class StabilityVerdict(
        val headline: String,
        val body: String,
        val tip: String?,
        val recommendedBufferSamples: Int?,
        val severity: VerdictSeverity,
    )

    const val MIN_BUFFER_SAMPLES = 128
    const val MAX_BUFFER_SAMPLES = 16384
    const val BUFFER_STEP_INCREMENT = 128

    private val STEP_UP_LADDER = listOf(512, 1024, 2048, 4096, 8192, MAX_BUFFER_SAMPLES)
    private val STEP_DOWN_LADDER = listOf(1024, 2048, 4096, 8192, MAX_BUFFER_SAMPLES)

    private const val MIN_ACTIVE_BLOCKS = 15
    private const val MIN_ACTIVE_RATIO = 0.25f
    private const val TIGHT_P99_THRESHOLD = 55f
    private const val TIGHT_MAX_THRESHOLD = 85f
    private const val BT_LIGHT_LOAD_P99 = 20f
    private const val LOW_LOAD_P99 = 25f
    private const val LOW_LOAD_MAX = 45f

    fun isValidBufferSize(samples: Int): Boolean =
        samples in MIN_BUFFER_SAMPLES..MAX_BUFFER_SAMPLES && samples % BUFFER_STEP_INCREMENT == 0

    fun stepUpBuffer(currentSamples: Int): Int? =
        STEP_UP_LADDER.firstOrNull { it > currentSamples }

    fun stepDownBuffer(currentSamples: Int): Int? =
        STEP_DOWN_LADDER.lastOrNull { it < currentSamples }

    fun evaluate(report: StabilitySampleReport): StabilityVerdict {
        val totalBlocks = report.activeBlocks + report.silentBlocks
        val activeRatio = if (totalBlocks > 0) report.activeBlocks.toFloat() / totalBlocks.toFloat() else 0f

        // 1. Not enough active audio to draw a reliable conclusion
        if (report.activeBlocks < MIN_ACTIVE_BLOCKS || activeRatio < MIN_ACTIVE_RATIO) {
            val quietDetail = if (report.activeBlocks == 0) {
                "No active audio reached TarnDSP during this ${report.durationSec}-second check, so there wasn't enough signal to measure."
            } else {
                "Audio was quiet or paused for most of this ${report.durationSec}-second check, so these numbers wouldn't tell the full story."
            }
            return StabilityVerdict(
                headline = "Too quiet to measure",
                body = "$quietDetail Make sure TarnDSP isn't bypassed, press play on a steady track, and try again.",
                tip = "Tip: Queue up a song before tapping Start so the whole test captures real playback.",
                recommendedBufferSamples = null,
                severity = VerdictSeverity.INSUFFICIENT_AUDIO,
            )
        }

        val currentLabel = formatSamples(report.currentBufferSamples)
        val p99Label = formatPct(report.p99LoadPct)
        val maxLabel = formatPct(report.maxLoadPct)

        // 2. Real AudioTrack dropouts occurred
        if (report.underrunDelta > 0) {
            val nextUp = stepUpBuffer(report.currentBufferSamples)
            val dropoutText = if (report.underrunDelta == 1) "1 brief dropout" else "${report.underrunDelta} brief dropouts"
            val nextLabel = nextUp?.let(::formatSamples)
            val convolverNote = if (report.convolverActive) {
                " Since Convolver is on, refreshing its speed calibration below (or easing off heavy impulse files) can also take pressure off your CPU."
            } else {
                ""
            }

            return when (report.scenario) {
                UsageScenario.POCKET_SCREEN_OFF -> {
                    val body = if (nextLabel != null) {
                        "Your phone had $dropoutText while locked or in your pocket. Android often slows down background cores to save battery when the screen turns off, which can starve a $currentLabel-sample buffer. Stepping up to $nextLabel samples gives the audio engine more breathing room between wakeups."
                    } else {
                        "Your phone still had $dropoutText while locked or in your pocket, even at the largest buffer ($currentLabel samples). That usually points to Android throttling background power when the screen turns off rather than buffer size."
                    }
                    StabilityVerdict(
                        headline = "A few slips with the screen off",
                        body = body,
                        tip = "Tip: Open Android's app settings for TarnDSP and set battery usage to Unrestricted so it isn't squeezed while your screen is locked.$convolverNote",
                        recommendedBufferSamples = nextUp,
                        severity = VerdictSeverity.WARNING,
                    )
                }

                UsageScenario.GAMING_HEAVY -> {
                    val body = if (nextLabel != null) {
                        "Heavy multitasking or gaming caused $dropoutText at $currentLabel samples. Big CPU or graphics bursts—and phone warmth—can briefly crowd out audio work. Moving up to $nextLabel samples gives those spikes enough room to pass without crackles."
                    } else {
                        "Heavy multitasking or gaming caused $dropoutText even at the largest buffer ($currentLabel samples). Intense CPU/heat spikes are briefly starving audio playback."
                    }
                    val gameTip = if (report.convolverActive) {
                        "Tip: Try turning on Auto-bypass games in Audio processing if you don't need effects in games, or switch Convolver off during heavy sessions."
                    } else {
                        "Tip: If you don't need EQ inside games, turning on Auto-bypass games above keeps both audio and frame rates smoother."
                    }
                    StabilityVerdict(
                        headline = "Dropouts under heavy load",
                        body = body,
                        tip = gameTip,
                        recommendedBufferSamples = nextUp,
                        severity = VerdictSeverity.WARNING,
                    )
                }

                UsageScenario.EVERYDAY_SCROLLING -> {
                    val body = when (report.route) {
                        OutputRouteType.BLUETOOTH -> {
                            if (nextLabel != null) {
                                "Everyday app switching on Bluetooth hit $dropoutText at $currentLabel samples. Wireless playback already adds scheduling bursts, so stepping up to $nextLabel samples smooths out those hiccups with practically no extra lag you'd ever feel."
                            } else {
                                "Everyday app switching on Bluetooth hit $dropoutText even at the largest buffer ($currentLabel samples). Try checking wireless signal interference or battery throttling."
                            }
                        }

                        OutputRouteType.BLUETOOTH_LE -> {
                            if (nextLabel != null) {
                                "Everyday app switching on Bluetooth LE Audio hit $dropoutText at $currentLabel samples. LE Audio (LC3 / Auracast) keeps wireless delay low at roughly 20 to 40 ms, so stepping up to $nextLabel samples smooths out those hiccups with only a modest bump in delay."
                            } else {
                                "Everyday app switching on Bluetooth LE Audio hit $dropoutText even at the largest buffer ($currentLabel samples). Try checking wireless signal interference or battery throttling."
                            }
                        }

                        else -> {
                            if (nextLabel != null) {
                                "Everyday app switching hit $dropoutText at $currentLabel samples. Moving up to $nextLabel samples gives your phone a wider safety cushion so quick taps and page loads don't cause tiny crackles."
                            } else {
                                "Everyday app switching hit $dropoutText even at the largest buffer ($currentLabel samples). Another app or aggressive battery saver may be holding up audio."
                            }
                        }
                    }
                    val tip = if (report.convolverActive) {
                        "Tip: Setting TarnDSP's battery usage to Unrestricted can help too.$convolverNote"
                    } else {
                        "Tip: If hiccups keep showing up, double-check that Android's battery usage for TarnDSP is set to Unrestricted."
                    }
                    StabilityVerdict(
                        headline = "A few hiccups while switching apps",
                        body = body,
                        tip = tip,
                        recommendedBufferSamples = nextUp,
                        severity = VerdictSeverity.WARNING,
                    )
                }
            }
        }

        // 3. Zero dropouts, but worst-case processing load is getting uncomfortably close to deadline
        if (report.p99LoadPct >= TIGHT_P99_THRESHOLD || report.maxLoadPct >= TIGHT_MAX_THRESHOLD) {
            val nextUp = stepUpBuffer(report.currentBufferSamples)
            val nextLabel = nextUp?.let(::formatSamples)
            val body = if (nextLabel != null) {
                "No dropouts this time—nice! Still, the busiest moments used $p99Label of your audio window ($maxLabel peak). A sudden notification, screen lock, or heavier track could push that over the edge. Stepping up to $nextLabel samples buys comfortable headroom."
            } else {
                "No dropouts this time, though the busiest moments used $p99Label of your audio window ($maxLabel peak). You're already at the largest buffer ($currentLabel samples), so trimming the heaviest effect is your best lever if crackles ever appear."
            }
            val tip = when {
                report.convolverActive ->
                    "Tip: Convolver is usually the heaviest effect in the chain—try refreshing Convolver speed calibration below, or pick a shorter impulse file."
                report.scenario == UsageScenario.GAMING_HEAVY ->
                    "Tip: Turning on Auto-bypass games above keeps heavy game bursts from competing with your sound engine."
                report.scenario == UsageScenario.POCKET_SCREEN_OFF ->
                    "Tip: Unrestricted battery access helps prevent your phone from slowing down audio when the screen turns off."
                report.route == OutputRouteType.BLUETOOTH ->
                    "Tip: Bluetooth already adds roughly 120 to 250 ms of wireless delay, so a larger buffer feels essentially the same."
                report.route == OutputRouteType.BLUETOOTH_LE ->
                    "Tip: Bluetooth LE Audio (LC3 / Auracast) keeps wireless delay low at roughly 20 to 40 ms, so stepping up one notch helps stability while keeping response snappy."
                else -> null
            }
            return StabilityVerdict(
                headline = "A bit tight under load",
                body = body,
                tip = tip,
                recommendedBufferSamples = nextUp,
                severity = VerdictSeverity.TIGHT,
            )
        }

        // 4. Bluetooth with zero dropouts — honest wireless latency tradeoff
        if (report.route == OutputRouteType.BLUETOOTH) {
            if (report.currentBufferSamples <= 1024 && report.p99LoadPct < BT_LIGHT_LOAD_P99) {
                return StabilityVerdict(
                    headline = "Bluetooth is working great!",
                    body = "Zero dropouts and breezy load ($p99Label at the busy end) at $currentLabel samples. Keep in mind Bluetooth codecs already add roughly 120 to 250 ms of wireless delay on their own, so staying right here is great—and if you ever hear a crackle when locking your screen or walking around, 2,048 samples adds safety with basically no extra lag.",
                    tip = if (report.scenario == UsageScenario.POCKET_SCREEN_OFF) {
                        "Tip: Keeping TarnDSP on Unrestricted battery helps wireless playback stay this smooth in your pocket."
                    } else {
                        null
                    },
                    recommendedBufferSamples = null,
                    severity = VerdictSeverity.EXCELLENT,
                )
            }

            if (report.currentBufferSamples < 2048) {
                return StabilityVerdict(
                    headline = "Smooth now, easy safety win",
                    body = "Zero dropouts at $currentLabel samples, though busy moments reached $p99Label. Because Bluetooth codecs already add roughly 120 to 250 ms of wireless delay, stepping up to 2,048 samples gives you the best stability cushion with basically no extra lag you'd notice.",
                    tip = null,
                    recommendedBufferSamples = 2048,
                    severity = VerdictSeverity.GOOD,
                )
            }

            val isLight = report.p99LoadPct < 30f && report.maxLoadPct < 55f
            return StabilityVerdict(
                headline = if (report.currentBufferSamples == 2048) "Sweet spot for Bluetooth!" else "Rock solid on Bluetooth!",
                body = "Zero dropouts and plenty of breathing room ($p99Label busy-end load) at $currentLabel samples. Bluetooth codecs already add roughly 120 to 250 ms of wireless delay on their own, so staying right around 2,048 samples gives you top stability with basically no extra lag.",
                tip = if (report.currentBufferSamples > 2048) {
                    "Tip: Everything is steady here. If you ever want play, pause, and skipping to respond a hair quicker, 2,048 samples is usually the Bluetooth sweet spot."
                } else {
                    null
                },
                recommendedBufferSamples = null,
                severity = if (isLight) VerdictSeverity.EXCELLENT else VerdictSeverity.GOOD,
            )
        }

        // 4b. Bluetooth LE Audio (LC3 / Auracast) with zero dropouts — low wireless latency (~20-40 ms)
        if (report.route == OutputRouteType.BLUETOOTH_LE) {
            if (report.currentBufferSamples <= 1024 && report.p99LoadPct < BT_LIGHT_LOAD_P99) {
                return StabilityVerdict(
                    headline = "Bluetooth LE Audio is working great!",
                    body = "Zero dropouts and breezy load ($p99Label at the busy end) at $currentLabel samples. Because Bluetooth LE Audio (LC3 / Auracast) keeps wireless delay low at roughly 20 to 40 ms, staying right here gives you crisp, responsive playback.",
                    tip = if (report.scenario == UsageScenario.POCKET_SCREEN_OFF) {
                        "Tip: Keeping TarnDSP on Unrestricted battery helps LE Audio stay this smooth in your pocket."
                    } else {
                        null
                    },
                    recommendedBufferSamples = null,
                    severity = VerdictSeverity.EXCELLENT,
                )
            }

            if (report.currentBufferSamples > 1024 &&
                report.p99LoadPct < LOW_LOAD_P99 &&
                report.maxLoadPct < LOW_LOAD_MAX
            ) {
                val nextDown = stepDownBuffer(report.currentBufferSamples)
                if (nextDown != null) {
                    val nextLabel = formatSamples(nextDown)
                    return StabilityVerdict(
                        headline = "Room to go snappier!",
                        body = "Zero dropouts and light load ($p99Label busy-end load, $maxLabel peak). Since Bluetooth LE Audio (LC3 / Auracast) already keeps wireless delay around 20 to 40 ms, dropping from $currentLabel to $nextLabel samples lets you actually feel that snappier response.",
                        tip = "Tip: If you turn on heavier effects like Convolver later, re-run this quick check to confirm everything stays dropout-free.",
                        recommendedBufferSamples = nextDown,
                        severity = VerdictSeverity.GOOD,
                    )
                }
            }

            val isLight = report.p99LoadPct < 30f && report.maxLoadPct < 55f
            return StabilityVerdict(
                headline = "Rock solid on LE Audio!",
                body = "Zero dropouts and plenty of headroom ($p99Label busy-end load, $maxLabel peak) at $currentLabel samples. Bluetooth LE Audio (LC3 / Auracast) stays nimble at roughly 20 to 40 ms of wireless delay, so this setup is already well balanced.",
                tip = if (report.scenario == UsageScenario.POCKET_SCREEN_OFF) {
                    "Tip: Keeping TarnDSP on Unrestricted battery helps LE Audio stay this steady in your pocket."
                } else {
                    null
                },
                recommendedBufferSamples = null,
                severity = if (isLight) VerdictSeverity.EXCELLENT else VerdictSeverity.GOOD,
            )
        }

        // 5. Wired/USB or Speaker with zero dropouts, low load, and room to step down
        if ((report.route == OutputRouteType.WIRED_OR_USB || report.route == OutputRouteType.SPEAKER) &&
            report.p99LoadPct < LOW_LOAD_P99 &&
            report.maxLoadPct < LOW_LOAD_MAX &&
            report.currentBufferSamples > 1024
        ) {
            val nextDown = stepDownBuffer(report.currentBufferSamples)
            if (nextDown != null) {
                val nextLabel = formatSamples(nextDown)
                val routePhrase = if (report.route == OutputRouteType.SPEAKER) "your speaker" else "wired or USB audio"
                val tip = if (report.scenario == UsageScenario.POCKET_SCREEN_OFF) {
                    "Tip: Lowering the buffer trims delay nicely, though staying at $currentLabel samples is also totally fine if maximum battery life matters more."
                } else {
                    "Tip: If you turn on heavier effects like Convolver later, re-run this quick check to confirm everything stays dropout-free."
                }
                return StabilityVerdict(
                    headline = "Room to go snappier!",
                    body = "Zero dropouts and your phone barely broke a sweat ($p99Label busy-end load, $maxLabel peak). On $routePhrase, dropping from $currentLabel to $nextLabel samples trims processing delay so pausing, scrubbing, and notifications feel a bit tighter.",
                    tip = tip,
                    recommendedBufferSamples = nextDown,
                    severity = VerdictSeverity.GOOD,
                )
            }
        }

        // 6. Already in the sweet spot!
        val isSuperLight = report.p99LoadPct < 30f && report.maxLoadPct < 55f
        val tip = when {
            report.scenario == UsageScenario.POCKET_SCREEN_OFF ->
                "Tip: Keeping TarnDSP's battery usage set to Unrestricted keeps screen-off playback just as steady."
            report.currentBufferSamples <= 512 ->
                "Tip: Going smaller than $currentLabel samples rarely feels faster for music and raises the chance of tiny crackles."
            else -> null
        }
        return StabilityVerdict(
            headline = "Rock solid!",
            body = "Zero dropouts and plenty of headroom ($p99Label busy-end load, $maxLabel peak) at $currentLabel samples. Your current setup is already right in the sweet spot, so no change is needed.",
            tip = tip,
            recommendedBufferSamples = null,
            severity = if (isSuperLight) VerdictSeverity.EXCELLENT else VerdictSeverity.GOOD,
        )
    }

    fun formatSamples(samples: Int): String {
        val raw = samples.toString()
        val out = StringBuilder(raw.length + 2)
        for (i in raw.indices) {
            if (i > 0 && (raw.length - i) % 3 == 0) out.append(',')
            out.append(raw[i])
        }
        return out.toString()
    }

    fun formatPct(pct: Float): String {
        val safe = if (pct.isFinite()) pct.coerceAtLeast(0f) else 0f
        return when {
            safe == 0f -> "0%"
            safe < 1f -> "<1%"
            else -> "${safe.roundToInt()}%"
        }
    }

    fun formatSampleRate(hz: Int): String {
        if (hz <= 0) return "-- kHz"
        return if (hz % 1000 == 0) {
            "${hz / 1000} kHz"
        } else {
            val tenths = (hz / 100.0).roundToInt()
            "${tenths / 10}.${tenths % 10} kHz"
        }
    }

    fun formatRouteName(route: OutputRouteType): String = when (route) {
        OutputRouteType.BLUETOOTH -> "Bluetooth"
        OutputRouteType.BLUETOOTH_LE -> "Bluetooth LE Audio"
        OutputRouteType.WIRED_OR_USB -> "Wired/USB"
        OutputRouteType.SPEAKER -> "Speaker"
        OutputRouteType.OTHER -> "Other output"
    }

    fun formatScenarioName(scenario: UsageScenario): String = when (scenario) {
        UsageScenario.POCKET_SCREEN_OFF -> "Pocket / Screen-off"
        UsageScenario.EVERYDAY_SCROLLING -> "Everyday Scrolling"
        UsageScenario.GAMING_HEAVY -> "Gaming / Heavy Multitasking"
    }

    fun formatSummaryLine(report: StabilitySampleReport): String {
        val drops = if (report.underrunDelta == 1) "1 dropout" else "${report.underrunDelta} dropouts"
        val base = "$drops \u00b7 ${formatPct(report.p99LoadPct)} p99 load \u00b7 ${formatSampleRate(report.sampleRate)} \u00b7 ${formatRouteName(report.route)}"
        return if (report.convolverActive) "$base \u00b7 Convolver on" else base
    }
}
