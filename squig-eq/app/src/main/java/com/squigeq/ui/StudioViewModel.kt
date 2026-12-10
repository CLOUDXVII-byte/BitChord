package com.squigeq.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.squigeq.data.BrandGroup
import com.squigeq.data.FLAT_TARGET
import com.squigeq.data.PhoneEntry
import com.squigeq.data.SquigRepository
import com.squigeq.data.SquigSource
import com.squigeq.dsp.AutoEqSolver
import com.squigeq.dsp.EqEngine
import com.squigeq.dsp.FreqGrid
import com.squigeq.export.PresetExporter
import com.squigeq.model.Band
import com.squigeq.model.BandLimits
import com.squigeq.model.Curve
import com.squigeq.model.defaultBands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max

data class StudioState(
    val sources: List<SquigSource> = SquigSource.BUILT_IN,
    val source: SquigSource = SquigSource.BUILT_IN.first(),
    val groups: List<BrandGroup> = emptyList(),
    val targets: List<String> = listOf(FLAT_TARGET),
    val model: PhoneEntry? = null,
    val target: String = FLAT_TARGET,
    val raw: Curve? = null,
    val rawRel: DoubleArray? = null,
    val targetRel: DoubleArray? = null,
    val referenceSpl: Double = 0.0,
    val bands: List<Band> = defaultBands(maxFreq = BandLimits.DEFAULT_CORRECTION_LIMIT),
    val eqResponse: DoubleArray = DoubleArray(FreqGrid.DISPLAY.size),
    val preamp: Double = 0.0,
    val forceMode: Boolean = false,
    val correctionLimitHz: Double = BandLimits.DEFAULT_CORRECTION_LIMIT,
    val solving: Boolean = false,
    val loading: Boolean = false,
    val cached: Boolean = false,
    val status: String = "Starting…",
    val error: String? = null,
    val selectedBandId: Long? = null,
    val splView: Boolean = false,
    val solverMaxError: Double = 0.0,
    val solverBandCount: Int = 0,
)

class StudioViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = SquigRepository(application)
    private var loadJob: Job? = null
    private var solveJob: Job? = null
    private var nextBandId = 1000L

    var state by mutableStateOf(StudioState())
        private set

    private val _solveProgress = MutableStateFlow(0)
    val solveProgress: StateFlow<Int> = _solveProgress.asStateFlow()

    init {
        viewModelScope.launch {
            val sources = runCatching { repository.registry() }.getOrElse { SquigSource.BUILT_IN }
            val preferred = sources.firstOrNull { it.id.startsWith("precog") }
                ?: sources.firstOrNull()
                ?: SquigSource.BUILT_IN.first()
            state = state.copy(sources = sources, source = preferred)
            loadSource(preferred)
        }
    }

    fun selectSource(source: SquigSource) {
        solveJob?.cancel()
        state = state.copy(
            source = source,
            groups = emptyList(),
            model = null,
            raw = null,
            rawRel = null,
            targetRel = null,
            targets = listOf(FLAT_TARGET),
            target = FLAT_TARGET,
            solverMaxError = 0.0,
            solverBandCount = 0,
        )
        loadSource(source)
    }

    private fun loadSource(source: SquigSource) {
        launchLoad {
            state = state.copy(loading = true, error = null, status = "Fetching ${source.name}…")
            try {
                val book = repository.phoneBook(source)
                val targetList = runCatching { repository.targets(source) }.getOrNull()
                val names = (listOf(FLAT_TARGET) + (targetList?.names ?: emptyList())).distinct()
                val defaultTarget = names.firstOrNull { it.equals("Harman 2019 IEM", ignoreCase = true) }
                    ?: names.firstOrNull { it.equals("IEF Neutral", ignoreCase = true) }
                    ?: names.firstOrNull { it != FLAT_TARGET }
                    ?: FLAT_TARGET

                state = state.copy(
                    groups = book.groups,
                    targets = names,
                    target = defaultTarget,
                    loading = false,
                    cached = book.cached,
                    status = "${book.count} models",
                )

                val first = book.groups.firstOrNull()?.phones?.firstOrNull()
                if (first != null) {
                    loadModel(first, defaultTarget)
                } else {
                    state = state.copy(loading = false, status = "No models found")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                state = state.copy(loading = false, error = friendly(error), status = "Database unavailable")
            }
        }
    }

    fun selectModel(entry: PhoneEntry) {
        solveJob?.cancel()
        launchLoad { loadModel(entry, state.target) }
    }

    private suspend fun loadModel(entry: PhoneEntry, targetName: String) {
        state = state.copy(model = entry, loading = true, error = null, status = "Measuring ${entry.fullName}…")
        try {
            val measurement = repository.measurement(state.source, entry.fileBase)
            val normalized = measurement.averaged.normalizedAt(1000.0)
            var targetError: String? = null
            val targetRel = runCatching { loadTargetArray(targetName) }.getOrElse { error ->
                targetError = friendly(error)
                DoubleArray(FreqGrid.DISPLAY.size)
            }
            state = state.copy(
                raw = measurement.averaged,
                rawRel = normalized.resample(FreqGrid.DISPLAY.freqs),
                targetRel = targetRel,
                referenceSpl = normalized.referenceDb,
                loading = false,
                cached = measurement.cached,
                error = targetError,
                solverMaxError = 0.0,
                solverBandCount = 0,
                status = "${entry.fullName} · ${measurement.averaged.points.size} pts",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            state = state.copy(loading = false, error = friendly(error), status = "Measurement unavailable")
        }
    }

    fun selectTarget(name: String) {
        solveJob?.cancel()
        state = state.copy(target = name, loading = true, error = null)
        launchLoad {
            try {
                val targetRel = loadTargetArray(name)
                state = state.copy(
                    targetRel = targetRel,
                    loading = false,
                    solverMaxError = 0.0,
                    solverBandCount = 0,
                    status = if (name == FLAT_TARGET) "Flat target" else "Target · $name",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                state = state.copy(loading = false, error = friendly(error))
            }
        }
    }

    private suspend fun loadTargetArray(name: String): DoubleArray {
        if (name == FLAT_TARGET || name.isBlank()) return DoubleArray(FreqGrid.DISPLAY.size)
        val curve = repository.targetCurve(state.source, name)
        return curve.normalizedAt(1000.0).resample(FreqGrid.DISPLAY.freqs)
    }

    fun autoEq(force: Boolean) {
        val raw = state.rawRel
        val target = state.targetRel
        if (raw == null || target == null) {
            state = state.copy(error = "Load a headphone measurement first")
            return
        }
        if (state.solving) return

        val limit = state.correctionLimitHz
        solveJob?.cancel()
        state = state.copy(
            solving = true,
            forceMode = force,
            error = null,
            status = if (force) "Force-matching…" else "Optimising…",
        )

        val startBands = state.bands.count { it.freq <= limit }
            .coerceIn(1, BandLimits.MAX_BANDS)
        val config = AutoEqSolver.Config(
            force = force,
            startBands = startBands,
            maxBands = BandLimits.MAX_BANDS,
            toleranceDb = if (force) 0.5 else BandLimits.STANDARD_SOLVER_TOLERANCE,
            smoothingOctaves = if (force) 0.0 else BandLimits.STANDARD_SMOOTHING_OCTAVES,
            maxGainDb = if (force) BandLimits.FORCE_MAX_GAIN else BandLimits.STANDARD_SOLVER_MAX_GAIN,
            maxQ = if (force) BandLimits.FORCE_MAX_Q else BandLimits.STANDARD_SOLVER_MAX_Q,
            limitHz = limit,
        )

        solveJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    AutoEqSolver().solveDisplay(raw, target, config) { count ->
                        _solveProgress.value = count
                    }
                }
                val limitLabel = if (limit < BandLimits.MAX_FREQ) {
                    " ≤ ${formatFrequency(limit)}"
                } else {
                    ""
                }
                state = withBands(result.bands.map { it.copy(id = nextBandId++) }).copy(
                    solving = false,
                    solverMaxError = result.maxErrorDb,
                    solverBandCount = result.bands.size,
                    status = "${result.bands.size} bands · ${formatDb(result.maxErrorDb, 2)} dB max residual$limitLabel",
                )
            } catch (cancelled: CancellationException) {
                state = state.copy(solving = false)
                throw cancelled
            } catch (error: Exception) {
                state = state.copy(solving = false, error = error.message ?: "AutoEQ failed")
            } finally {
                _solveProgress.value = 0
            }
        }
    }

    fun setCorrectionLimit(hz: Double) {
        val limit = hz.coerceIn(BandLimits.MIN_LIMIT_FREQ, BandLimits.MAX_FREQ)
        state = state.copy(correctionLimitHz = limit)
        val clamped = state.bands.count { it.freq > limit }
        state = withBands(state.bands).copy(
            solverMaxError = 0.0,
            solverBandCount = 0,
            status = if (limit >= BandLimits.MAX_FREQ) {
                "Correction limit off"
            } else {
                "Correction limit ${formatFrequency(limit)}" +
                    if (clamped > 0) " · $clamped clamped" else ""
            },
        )
    }

    fun setForceMode(enabled: Boolean) {
        state = state.copy(forceMode = enabled)
    }

    fun addBand() {
        if (state.bands.size >= BandLimits.MAX_BANDS) {
            state = state.copy(error = "31 bands is the maximum")
            return
        }
        val id = nextBandId++
        val band = Band(id = id, freq = 1000.0, gain = 0.0, q = 1.41)
        state = withBands((state.bands + band).sortedBy { it.freq })
    }

    fun removeBand(id: Long) {
        state = withBands(state.bands.filterNot { it.id == id })
        if (state.selectedBandId == id) state = state.copy(selectedBandId = null)
    }

    fun updateBand(id: Long, transform: (Band) -> Band) {
        val updated = state.bands.map { if (it.id == id) transform(it).clamped() else it }
        state = withBands(updated)
    }

    fun selectBand(id: Long?) {
        state = state.copy(selectedBandId = id)
    }

    fun reset() {
        solveJob?.cancel()
        _solveProgress.value = 0
        state = withBands(defaultBands(maxFreq = state.correctionLimitHz)).copy(
            selectedBandId = null,
            forceMode = false,
            solving = false,
            solverMaxError = 0.0,
            solverBandCount = 0,
            status = "Reset · 20 flat bands",
        )
    }

    fun setSplView(enabled: Boolean) {
        state = state.copy(splView = enabled)
    }

    fun clearError() {
        state = state.copy(error = null)
    }

    fun presetName(): String {
        val model = state.model?.fullName ?: "SquigEQ"
        return "$model (${state.target})"
    }

    fun powerampExport(): String =
        PresetExporter.powerampJson(presetName(), state.preamp, exportBands())

    fun apoExport(): String =
        PresetExporter.equalizerApo(presetName(), state.preamp, exportBands())

    private fun exportBands(): List<Band> =
        state.bands.filter { it.freq <= state.correctionLimitHz }

    fun exportFileName(extension: String): String =
        PresetExporter.safeFileName(presetName()) + "." + extension

    private fun withBands(bands: List<Band>): StudioState {
        val response = EqEngine.sumResponse(bands, FreqGrid.DISPLAY, state.correctionLimitHz)
        val preamp = -max(0.0, response.maxOrNull() ?: 0.0)
        return state.copy(bands = bands, eqResponse = response, preamp = preamp)
    }

    private fun launchLoad(block: suspend () -> Unit) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch { block() }
    }

    private fun friendly(error: Throwable): String = when (error) {
        is java.net.UnknownHostException -> "No network connection"
        is java.net.SocketTimeoutException -> "The database timed out"
        is javax.net.ssl.SSLException -> "Secure connection failed"
        is java.io.IOException -> error.message?.let {
            if (it.contains("HTTP 403")) {
                "This database blocks downloads. Try another source."
            } else {
                it
            }
        } ?: "Network error"
        else -> error.message ?: "Something went wrong"
    }
}
