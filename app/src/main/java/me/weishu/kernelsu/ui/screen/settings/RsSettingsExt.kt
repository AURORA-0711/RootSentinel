package me.weishu.kernelsu.ui.screen.settings

import androidx.compose.runtime.Immutable

/**
 * RootSentinel extension for KernelSU's settings screen: RootSentinel's own
 * privacy/update/device rows, rendered as one extra card inside the copied
 * SettingPager (Miuix and Material variants) just above the send-log/about
 * card. The KernelSU SettingsUiState/SettingsScreenActions stay untouched.
 */
@Immutable
data class RsPrivacyState(
    val telemetryEnabled: Boolean,
    val crashUploadEnabled: Boolean,
    val autoExport: Boolean,
    val keepHistory: Boolean,
    // v2.22.70: 界面皮肤（"ksu" / "sukisu"）与主页背景图状态
    val uiSkin: String,
    val hasCustomBg: Boolean,
    // v2.23.0: 设备身份摘要（kid 前缀 + 密钥等级），无身份时为提示文案
    val identitySummary: String,
)

@Immutable
data class RsSettingsActions(
    val onSetTelemetryEnabled: (Boolean) -> Unit,
    val onSetCrashUploadEnabled: (Boolean) -> Unit,
    val onSetAutoExport: (Boolean) -> Unit,
    val onSetKeepHistory: (Boolean) -> Unit,
    val onCheckUpdateClick: () -> Unit,
    val onOpenDevice: () -> Unit,
    // v2.22.70
    val onSetUiSkin: (String) -> Unit,
    val onPickHomeBg: () -> Unit,
    val onResetHomeBg: () -> Unit,
    // v2.23.0
    val onResetIdentity: () -> Unit,
)
