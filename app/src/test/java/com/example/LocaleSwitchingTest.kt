package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import com.example.ui.MainViewModel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS")
class LocaleSwitchingTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun switchBetweenRussianAndEnglish_localizesMoreMenuAndSheetsAndDialogs() {
        val vm = ViewModelProvider(composeRule.activity)[MainViewModel::class.java]

        // Switch to Russian
        composeRule.runOnIdle {
            vm.setAppLanguage(AppLanguage.RU)
        }
        composeRule.waitForIdle()

        // Bottom bar reflects Russian
        composeRule.onNodeWithText("Ещё", useUnmergedTree = true).assertIsDisplayed()

        // More menu bottom sheet reflects Russian
        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Дополнительно").assertIsDisplayed()
        composeRule.onNodeWithText("Тестер маршрутов").assertIsDisplayed()
        composeRule.onNodeWithText("Проверка доменов и IP по вашим правилам").assertIsDisplayed()
        composeRule.onNodeWithText("Экспорт и интеграция").assertIsDisplayed()
        composeRule.onNodeWithText("Экспорт JSON/TOML конфигов и кода интеграции").assertIsDisplayed()
        composeRule.onNodeWithText("Настройки").assertIsDisplayed()
        composeRule.onNodeWithText("DNS, Sniffing, IPv6, режим, язык и тема").assertIsDisplayed()
        composeRule.onNodeWithText("Логи и уведомления").assertIsDisplayed()
        composeRule.onNodeWithText("Фильтр журнала, размер буфера и скорость в шторке").assertIsDisplayed()

        // Open GeneralSettingsSheet from More menu and verify IPv6, DNS, Sniffing, and Resolve Server live there
        composeRule.onNodeWithTag("more_item_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Сеть").assertIsDisplayed()
        composeRule.onNodeWithTag("disable_ipv6_switch").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Полностью отключить IPv6").assertIsDisplayed()
        composeRule.onNodeWithText("DNS и Sniffing для VPN").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("vpn_sniffing_switch").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("vpn_resolve_server_switch").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("close_general_settings_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        // Open LogSettingsSheet from More menu and verify Russian strings
        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("more_item_logs").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Настройки логов и уведомлений").assertIsDisplayed()
        composeRule.onNodeWithText("Вести живой журнал подключений").assertIsDisplayed()
        composeRule.onNodeWithText("Прокси и блок").assertIsDisplayed()
        composeRule.onNodeWithTag("save_log_settings_button").performScrollTo().assertIsDisplayed()

        // Close LogSettingsSheet
        composeRule.onNodeWithTag("save_log_settings_button").performClick()
        composeRule.waitForIdle()

        // Open AboutSheet from More menu and verify Russian strings, credits, links, and MIT license
        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("more_item_about").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("О приложении TrustRoute").assertIsDisplayed()
        composeRule.onNodeWithTag("about_app_dev_link").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("MOROZ team").assertIsDisplayed()
        composeRule.onNodeWithText("https://github.com/MOROZteam").assertIsDisplayed()
        composeRule.onNodeWithTag("about_protocol_repo_link").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("TrustTunnel (AdGuard)").assertIsDisplayed()
        composeRule.onNodeWithText("https://github.com/TrustTunnel/TrustTunnel").assertIsDisplayed()
        composeRule.onNodeWithText("Лицензия MIT").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("close_about_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        // Verify AlertDialog (Presets on Rules screen) reflects Russian
        composeRule.onNodeWithTag("nav_rules").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("presets_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Пресеты маршрутизации").assertIsDisplayed()
        composeRule.onNodeWithText("РФ напрямую + блок рекламы").assertIsDisplayed()
        composeRule.onNodeWithText("Закрыть").performClick()
        composeRule.waitForIdle()

        // Switch back to English and verify More menu and About switch back
        composeRule.runOnIdle {
            vm.setAppLanguage(AppLanguage.EN)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("More", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("More Tools").assertIsDisplayed()
        composeRule.onNodeWithText("Route Tester").assertIsDisplayed()
        composeRule.onNodeWithText("Export & Integration").assertIsDisplayed()
        composeRule.onNodeWithText("Settings").assertIsDisplayed()
        composeRule.onNodeWithText("Logs & Notifications").assertIsDisplayed()
        composeRule.onNodeWithText("About").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("more_item_about").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("About TrustRoute").assertIsDisplayed()
        composeRule.onNodeWithText("MIT License").performScrollTo().assertIsDisplayed()
    }
}
