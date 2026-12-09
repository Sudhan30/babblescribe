package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Licences screen labels and descriptions read from resources in the phone's language; project and licence names stay as written. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LicencesScreenLocaleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun `in Chinese the rows, the descriptions and the not affiliated line are Chinese and the names stay`() {
        compose.setContent { BabbleFlowTheme(false) { LicencesScreen(compose.activity) } }
        for (text in listOf(
            "BabbleScribe 许可证", "Apache License 2.0", "声明和署名", "上游项目、字体和语音模型", "Inter 字体许可证", "SIL Open Font License 1.1",
            "sherpa-onnx 许可证", "ONNX Runtime 许可证", "MIT License", "LiteRT LM 第三方声明", "库中包含的开源代码", "pyannote segmentation 许可证", "MIT License，说话人标签",
            "Nemotron 许可证", "OpenMDW License 1.1，语音模型", "3D-Speaker CAM++ 许可证", "Apache License 2.0，说话人标签",
            "BabbleScribe 与 ElevenLabs、OpenAI、OpenRouter、Groq、Anthropic 或 Google 没有任何关联。",
        )) {
            assertTrue(text, compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        }
        compose.onNodeWithText("BabbleScribe licence").assertDoesNotExist()
        compose.onNodeWithText("Notices and attributions").assertDoesNotExist()
        compose.onNodeWithText("MIT License, speaker labels").assertDoesNotExist()
        compose.onNodeWithText("BabbleScribe is not affiliated with ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic or Google.").assertDoesNotExist()
    }

    @Test fun `in Chinese the missing text line is Chinese`() {
        assertEquals("许可证文本不可用。", readLegalAsset(compose.activity, "legal/does-not-exist"))
    }
}
