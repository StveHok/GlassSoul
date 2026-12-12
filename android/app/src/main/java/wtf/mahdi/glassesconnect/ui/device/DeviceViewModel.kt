package wtf.mahdi.glassesconnect.ui.device

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.UiState
import wtf.mahdi.glassesconnect.protocol.GlassesCommands
import wtf.mahdi.glassesconnect.ui.ControllerViewModel
import wtf.mahdi.glassesconnect.ui.gallery.GalleryItem
import wtf.mahdi.glassesconnect.ui.gallery.PhoneGallery

data class DeviceState(
    val ui: UiState,
    val recent: List<GalleryItem>,
    val totalSyncedCount: Int = 0,
) {
    val ready get() = ui.ready
    val recording get() = ui.recordingSince != null
    /** cameraStatus (GlassesEvents.cameraLabel): 0 idle, 1 capturing, 5 recording video, 2/3 busy. */
    val cameraBusy get() = ui.cameraStatus?.let { it != 0L && it != 5L } == true
    val needsSetup get() = ui.token.isBlank() || ui.address.isBlank()
}

class DeviceViewModel(c: GlassesController, private val gallery: PhoneGallery) : ControllerViewModel(c) {
    val state: StateFlow<DeviceState> = combine(c.ui, gallery.items) { ui, phone ->
        DeviceState(
            ui = ui,
            recent = GalleryItem.combine(phone, ui.pending, ui.thumbs).take(4),
            totalSyncedCount = phone.size,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DeviceState(c.ui.value, emptyList(), 0))

    fun connect() = c.connect()

    fun setTakeover(enabled: Boolean) {
        if (enabled && state.value.needsSetup) {
            message("请先完成眼镜配对与密钥配置")
            return
        }
        c.setTakeoverEnabled(enabled)
        if (!enabled) message("已释放眼镜连接，可直接使用官方小米眼镜 App")
    }

    fun photo() {
        if (!c.ui.value.ready) return message("请先连接眼镜")
        if (c.ui.value.recordingSince != null) return message("请先停止当前录像")
        if (GlassesCommands.misDid.isEmpty()) message("请先按一次眼镜拍摄键，以便应用获取相机 ID")
        c.send(command("take_photo"))
    }

    /** MIoT toggle-record: the same command starts and stops; state comes back as cameraStatus 5. */
    fun video() {
        if (!c.ui.value.ready) return message("请先连接眼镜")
        c.send(command("toggle_record"))
    }

    fun record(start: Boolean) = c.requestRecording(start)

    fun sync() {
        if (!c.ui.value.ready) return message("请先连接眼镜")
        c.syncGallery()
    }

    fun loadSettings() { if (c.ui.value.ready && c.ui.value.settings == null) c.readSettings() }

    private fun command(key: String) = GlassesCommands.catalog.first { it.key == key }
}
