package com.quicklauncher.app.recents

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class RecentsMode { HIDDEN, DRAG, OVERVIEW }

data class RecentsUiState(
    val visible: Boolean = false,
    val mode: RecentsMode = RecentsMode.HIDDEN,
    val progress: Float = 0f,
    val fromHome: Boolean = false,
    val gestureSeq: Int = 0,
    val currentPath: String = "",
    val backgroundColorPath: String = "",
    val captureReady: Boolean = false,
    val tasksLoaded: Boolean = false,
    val topPackage: String = "",
    val topIsHome: Boolean = true,
    val tasks: List<RecentsTask> = emptyList(),
    val currentTaskId: Int = -1,
    val selectedTaskId: Int = -1
)

/**
 * State machine for one gesture/animation. All helper lines and UI callbacks are marshalled onto
 * the main thread, so state transitions are simple and race-free.
 */
class RecentsOverlayController(
    private val send: (String) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(RecentsUiState())
    val state: StateFlow<RecentsUiState> = _state

    private var pendingShow = false
    private var captureTimeout: Runnable? = null
    private var dragToken = 0

    private var lastCaptureSeq = -1
    private var lastCurrentPath = ""
    private var lastBackgroundPath = ""

    private var taskBuffer: MutableList<RecentsTask>? = null
    private var topPackageBuffer = ""
    private var topIsHomeBuffer = true

    fun onHelperLine(line: String) {
        main.post { handleLine(line) }
    }

    fun onHelperDisconnected() {
        main.post { dismiss() }
    }

    private fun handleLine(line: String) {
        when {
            line.startsWith("CURRENT ") -> handleCurrent(line)
            line.startsWith("SHOW ") -> handleShow(line)
            line.startsWith("MOVE ") -> handleMove(line)
            line == "HOLD" || line.startsWith("HOLD ") -> handleHold()
            line.startsWith("UP ") -> handleUp(line)
            line == "CANCEL" -> handleCancel()
            line == "TASKS_BEGIN" -> {
                taskBuffer = ArrayList()
                topPackageBuffer = ""
                topIsHomeBuffer = true
            }
            line.startsWith("TOP|") -> {
                if (taskBuffer != null) {
                    val parts = line.split('|', limit = 3)
                    topPackageBuffer = parts.getOrElse(1) { "" }
                    topIsHomeBuffer = parts.getOrElse(2) { "1" } == "1"
                }
            }
            line.startsWith("TASK|") -> {
                if (taskBuffer != null) parseTask(line)?.let { taskBuffer!!.add(it) }
            }
            line == "TASKS_END" -> finishTaskList()
            line.startsWith("HELLO") || line == "PONG" -> Unit
        }
    }

    private fun parseTask(line: String): RecentsTask? {
        val parts = line.split('|')
        if (parts.size < 6) return null
        val id = parts[1].toIntOrNull() ?: return null
        val pkg = parts[2]
        val label = parts[3].ifBlank { pkg }
        val snapshot = parts[4]
        return RecentsTask(id, pkg, label, snapshot, parts[5])
    }

    private fun handleShow(line: String) {
        val parts = line.split(' ')
        val seq = parts.getOrNull(1)?.toIntOrNull() ?: -1
        val p = parts.getOrNull(2)?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f
        val fromHome = parts.getOrNull(3) == "1"

        dragToken++
        cancelCaptureTimeout()
        topPackageBuffer = ""
        topIsHomeBuffer = fromHome

        val cacheHit = seq == lastCaptureSeq && lastCurrentPath.isNotEmpty()
        pendingShow = true
        _state.value = RecentsUiState(
            visible = cacheHit,
            mode = RecentsMode.DRAG,
            progress = p,
            fromHome = fromHome,
            gestureSeq = seq,
            currentPath = if (seq == lastCaptureSeq) lastCurrentPath else "",
            backgroundColorPath = if (seq == lastCaptureSeq) lastBackgroundPath else "",
            captureReady = cacheHit
        )
        if (!cacheHit) {
            val token = dragToken
            val timeout = Runnable {
                if (pendingShow && token == dragToken && _state.value.mode != RecentsMode.HIDDEN) {
                    pendingShow = false
                    captureTimeout = null
                    _state.value = _state.value.copy(visible = true, captureReady = true)
                }
            }
            captureTimeout = timeout
            main.postDelayed(timeout, 260)
        }
        send("LIST")
    }

    private fun handleCurrent(line: String) {
        val parts = line.split(' ')
        val seq = parts.getOrNull(1)?.toIntOrNull() ?: return
        val path = parts.getOrNull(2).orEmpty()
        val bg = parts.getOrNull(3).orEmpty()
        lastCaptureSeq = seq
        lastCurrentPath = path
        lastBackgroundPath = bg
        val s = _state.value
        if (s.mode == RecentsMode.HIDDEN || s.gestureSeq != seq) return
        cancelCaptureTimeout()
        pendingShow = false
        _state.value = s.copy(
            visible = true,
            captureReady = true,
            currentPath = path,
            backgroundColorPath = bg
        )
    }

    private fun handleMove(line: String) {
        val p = line.split(' ').getOrNull(1)?.toFloatOrNull()?.coerceIn(0f, 1f) ?: return
        val s = _state.value
        if (s.mode != RecentsMode.DRAG) return
        _state.value = s.copy(progress = p)
    }

    private fun handleHold() {
        val s = _state.value
        if (s.mode != RecentsMode.DRAG) return
        _state.value = s.copy(mode = RecentsMode.OVERVIEW, visible = true)
    }

    private fun handleUp(line: String) {
        val parts = line.split(' ')
        val held = parts.getOrNull(1) == "1"
        val p = parts.getOrNull(2)?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 0f
        val velocity = parts.getOrNull(3)?.toFloatOrNull() ?: 0f
        val s = _state.value
        if (s.mode != RecentsMode.DRAG) return
        val openOverview = held || p >= 0.85f
        if (openOverview) {
            _state.value = s.copy(mode = RecentsMode.OVERVIEW, visible = true)
        } else if (s.fromHome) {
            dismiss()
        } else if (p > 0.06f || velocity > 900f) {
            quickHome()
        } else {
            dismiss()
        }
    }

    private fun handleCancel() {
        val s = _state.value
        if (s.mode == RecentsMode.DRAG || s.mode == RecentsMode.OVERVIEW) dismiss()
    }

    private fun finishTaskList() {
        val tasks = taskBuffer ?: return
        taskBuffer = null
        val s = _state.value
        if (s.mode == RecentsMode.HIDDEN) return
        val topIsHome = topIsHomeBuffer || topPackageBuffer.isEmpty()
        val currentTaskId = if (!topIsHome && !s.fromHome) {
            (tasks.firstOrNull { it.packageName == topPackageBuffer } ?: tasks.firstOrNull())?.taskId ?: -1
        } else -1
        val selected = tasks.firstOrNull { it.taskId == s.selectedTaskId }?.taskId
            ?: currentTaskId.takeIf { it >= 0 }
            ?: tasks.firstOrNull()?.taskId
            ?: -1
        _state.value = s.copy(
            tasksLoaded = true,
            topPackage = topPackageBuffer,
            topIsHome = topIsHome,
            tasks = tasks,
            currentTaskId = currentTaskId,
            selectedTaskId = selected
        )
    }

    private fun cancelCaptureTimeout() {
        captureTimeout?.let { main.removeCallbacks(it) }
        captureTimeout = null
    }

    private fun resetState() {
        dragToken++
        pendingShow = false
        cancelCaptureTimeout()
        taskBuffer = null
        _state.value = RecentsUiState()
    }

    fun dismiss() {
        if (_state.value.mode == RecentsMode.HIDDEN && !pendingShow) return
        resetState()
    }

    private fun quickHome() {
        send("HOME")
        resetState()
    }

    fun onBackPressed() {
        if (_state.value.mode != RecentsMode.HIDDEN) dismiss()
    }

    fun onPageSelected(taskId: Int) {
        val s = _state.value
        if (s.mode == RecentsMode.HIDDEN || s.selectedTaskId == taskId) return
        if (s.tasks.none { it.taskId == taskId }) return
        _state.value = s.copy(selectedTaskId = taskId)
    }

    fun launchTask(task: RecentsTask) {
        if (_state.value.mode != RecentsMode.OVERVIEW) return
        send("LAUNCH ${task.taskId}")
        resetState()
    }

    fun removeTask(task: RecentsTask) {
        val s = _state.value
        if (s.mode != RecentsMode.OVERVIEW) return
        send("REMOVE ${task.taskId}")
        val index = s.tasks.indexOfFirst { it.taskId == task.taskId }
        val remaining = s.tasks.filterNot { it.taskId == task.taskId }
        if (remaining.isEmpty()) {
            send("HOME")
            resetState()
            return
        }
        val nextSelected = when {
            s.selectedTaskId != task.taskId -> s.selectedTaskId
            index >= remaining.size -> remaining.last().taskId
            else -> remaining[index].taskId
        }
        _state.value = s.copy(
            tasks = remaining,
            tasksLoaded = true,
            currentTaskId = if (s.currentTaskId == task.taskId) -1 else s.currentTaskId,
            selectedTaskId = nextSelected
        )
    }

    fun clearAll() {
        if (_state.value.mode != RecentsMode.OVERVIEW) return
        send("CLEARALL")
        resetState()
    }
}
