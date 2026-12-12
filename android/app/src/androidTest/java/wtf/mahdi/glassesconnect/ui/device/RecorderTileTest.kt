package wtf.mahdi.glassesconnect.ui.device

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import wtf.mahdi.glassesconnect.RecorderPhase
import wtf.mahdi.glassesconnect.RecorderState
import wtf.mahdi.glassesconnect.UiState
import wtf.mahdi.glassesconnect.ui.theme.XiaoTheme

class RecorderTileTest {
    @get:Rule val compose = createComposeRule()

    @Test fun repeatedTouchesOnlyIssueOneStartAndOneStop() {
        val ui = mutableStateOf(UiState())
        val issued = mutableListOf<Boolean>()
        compose.setContent {
            val current = ui.value
            XiaoTheme {
                Column {
                    Actions(DeviceState(current, emptyList()), {}, {}, {
                        val start = current.audioSince == null
                        issued.add(start)
                        val next = current.recorder.begin(start, if (start) 0 else 2000, 10_000)!!
                        ui.value = current.copy(recorder = next)
                    }, {})
                }
            }
        }
        compose.onNodeWithText("录音").assertIsNotEnabled()
        compose.runOnIdle { ui.value = UiState(ready = true, recorder = RecorderState(RecorderPhase.IDLE)) }
        compose.onNodeWithText("录音").assertIsEnabled().performClick()
        compose.onNodeWithText("正在开始…").assertIsNotEnabled().performTouchInput { doubleClick() }
        compose.runOnIdle {
            assertEquals(listOf(true), issued)
            ui.value = ui.value.copy(recorder = ui.value.recorder.response(0))
        }
        compose.onNodeWithText("停止录音").assertIsEnabled().performClick()
        compose.onNodeWithText("正在停止…").assertIsNotEnabled().performTouchInput { doubleClick() }
        compose.runOnIdle {
            assertEquals(listOf(true, false), issued)
            ui.value = ui.value.copy(recorder = ui.value.recorder.report(2, null, 2200, 10_200))
        }
        compose.onNodeWithText("录音").assertIsEnabled()
    }
}
