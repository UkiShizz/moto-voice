package com.motovoice

import android.Manifest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.rule.GrantPermissionRule
import org.junit.Rule
import org.junit.Test

class MotoVoiceUiTest {
    @get:Rule(order = 0)
    val microphonePermission: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun lobbyShowsNameAndCreateControls() {
        composeRule.onNodeWithText("MOTO VOICE").assertIsDisplayed()
        composeRule.onNodeWithText("Твоё имя").assertIsDisplayed()
        composeRule.onNodeWithText("Создать комнату").assertIsDisplayed()
    }
}
