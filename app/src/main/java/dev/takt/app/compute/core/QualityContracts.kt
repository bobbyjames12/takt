package dev.takt.app.compute.core

/**
 * Shared quality, provenance, and coverage contracts across all physiological extractors,
 * personal baselines, and downstream domain evaluators.
 */
enum class MeasurementQuality {
    HIGH,
    MEDIUM,
    LOW,
    INSUFFICIENT;

    companion object {
        fun parseOrDefault(raw: String?, default: MeasurementQuality = HIGH): MeasurementQuality =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: default
    }
}

enum class MetricSource {
    WHOOP_1HZ,
    WHOOP_EXPORT,
    REDMI_WATCH,
    OMRON_M7,
    XIAOMI_S400;

    companion object {
        fun fromSourceKind(raw: String?): MetricSource = when (raw?.trim()?.uppercase()) {
            "WHOOP_EXPORT" -> WHOOP_EXPORT
            "REDMI_WATCH", "REDMI" -> REDMI_WATCH
            "OMRON_M7" -> OMRON_M7
            "XIAOMI_S400" -> XIAOMI_S400
            else -> WHOOP_1HZ
        }
    }
}

data class CoverageMetrics(
    val validSeconds: Int,
    val totalSeconds: Int,
    val validWindows: Int = 0,
    val totalWindows: Int = 0,
    val artifactFraction: Double = 0.0
) {
    val coverageFraction: Double
        get() = if (totalSeconds > 0) (validSeconds.toDouble() / totalSeconds).coerceIn(0.0, 1.0) else 0.0
}

data class QualifiedValue<T>(
    val value: T?,
    val quality: MeasurementQuality,
    val coverage: CoverageMetrics,
    val reason: String? = null
) {
    val isUsableForScoring: Boolean
        get() = value != null && quality != MeasurementQuality.INSUFFICIENT

    val isUsableForBaseline: Boolean
        get() = value != null && (quality == MeasurementQuality.HIGH || quality == MeasurementQuality.MEDIUM)

    companion object {
        fun <T> insufficient(reason: String, coverage: CoverageMetrics = CoverageMetrics(0, 0)): QualifiedValue<T> =
            QualifiedValue(value = null, quality = MeasurementQuality.INSUFFICIENT, coverage = coverage, reason = reason)
    }
}

data class DatedMetric(
    val dateIso: String,
    val value: Double,
    val quality: MeasurementQuality = MeasurementQuality.HIGH,
    val isIllness: Boolean = false,
    val source: MetricSource = MetricSource.WHOOP_1HZ
)
