package com.stmini.app.ui

import com.stmini.app.platform.AppThemeMode
import com.stmini.app.platform.CodeBlockCollapseMode
import com.stmini.app.webview.HostLifecycleState
import com.stmini.core.model.*
import java.util.Locale

internal fun ProviderKind.labelZh(): String = when (this) {
    ProviderKind.OPENAI_COMPATIBLE -> "OpenAI 兼容"
    ProviderKind.ANTHROPIC -> "Anthropic"
    ProviderKind.GEMINI -> "Google Gemini"
}

internal fun OpenAiWireMode.labelZh(): String = when (this) {
    OpenAiWireMode.CHAT_COMPLETIONS -> "标准对话接口"
    OpenAiWireMode.RESPONSES -> "Responses 接口"
}

internal fun GroupActivationStrategy.labelZh(): String = when (this) {
    GroupActivationStrategy.NATURAL -> "自然轮流"
    GroupActivationStrategy.LIST -> "列表顺序"
    GroupActivationStrategy.POOLED -> "加权轮询"
    GroupActivationStrategy.MANUAL -> "手动点名"
}

internal fun TtsEngineKind.labelZh(): String = when (this) {
    TtsEngineKind.SYSTEM -> "系统朗读"
    TtsEngineKind.EDGE_TTS -> "Edge 免费语音"
    TtsEngineKind.OPENAI_COMPATIBLE -> "OpenAI 兼容"
    TtsEngineKind.ELEVENLABS -> "ElevenLabs"
    TtsEngineKind.AZURE_TTS -> "Azure 语音"
}

internal fun SttEngineKind.labelZh(): String = when (this) {
    SttEngineKind.SYSTEM -> "系统语音识别"
    SttEngineKind.WHISPER_API -> "Whisper 接口"
}

internal fun AutoSpeakMode.labelZh(): String = when (this) {
    AutoSpeakMode.OFF -> "关闭"
    AutoSpeakMode.VOICE_ONLY -> "仅角色回复"
    AutoSpeakMode.ALL -> "全部消息"
}

internal fun ImageBackendKind.labelZh(): String = when (this) {
    ImageBackendKind.NAI -> "NovelAI"
    ImageBackendKind.COMFYUI -> "ComfyUI"
    ImageBackendKind.WEBUI -> "WebUI (A1111/Forge)"
}

internal fun ComfyPresetKind.labelZh(): String = when (this) {
    ComfyPresetKind.ILLUSTRATION -> "插画"
    ComfyPresetKind.COMIC -> "分镜漫画"
}

internal fun ComfyPresetMode.labelZh(): String = when (this) {
    ComfyPresetMode.SIMPLE -> "简明参数"
    ComfyPresetMode.CUSTOM -> "自定义工作流"
}

internal fun ImageOrientation.labelZh(): String = when (this) {
    ImageOrientation.PORTRAIT -> "竖屏"
    ImageOrientation.LANDSCAPE -> "横屏"
}

internal fun ImageRecordStatus.labelZh(): String = when (this) {
    ImageRecordStatus.QUEUED -> "排队中"
    ImageRecordStatus.GENERATING -> "绘制中"
    ImageRecordStatus.READY -> "已就绪"
    ImageRecordStatus.FAILED -> "绘制失败"
    ImageRecordStatus.CANCELLED -> "已取消"
}

internal fun BackupRestoreMode.labelZh(): String = when (this) {
    BackupRestoreMode.MERGE -> "合并恢复"
    BackupRestoreMode.OVERWRITE -> "覆盖恢复"
}

internal fun AppThemeMode.labelZh(): String = when (this) {
    AppThemeMode.SYSTEM -> "跟随系统"
    AppThemeMode.LIGHT -> "暖纸浅色"
    AppThemeMode.DARK -> "暖炭深色"
}

internal fun CodeBlockCollapseMode.labelZh(): String = when (this) {
    CodeBlockCollapseMode.FRONTEND_ONLY -> "仅折叠前端"
    CodeBlockCollapseMode.ALL -> "全部折叠"
    CodeBlockCollapseMode.DISABLED -> "禁用折叠"
}

internal fun VariableScopeKind.labelZh(): String = when (this) {
    VariableScopeKind.GLOBAL -> "全局"
    VariableScopeKind.CHARACTER -> "角色"
    VariableScopeKind.CHAT -> "对话"
    VariableScopeKind.MESSAGE -> "楼层"
    VariableScopeKind.PRESET -> "预设"
    VariableScopeKind.EXTENSION -> "扩展"
    VariableScopeKind.SCRIPT -> "脚本"
}

internal fun PlanStatus.labelZh(): String = when (this) {
    PlanStatus.READY -> "就绪"
    PlanStatus.UNCONFIGURED -> "未配置"
    PlanStatus.MISSING_POOL_ENTRY -> "缺少模型池节点"
    PlanStatus.MISSING_API_KEY -> "缺少密钥"
}

internal fun HostLifecycleState.labelZh(): String = when (this) {
    HostLifecycleState.READY -> "就绪"
    HostLifecycleState.CREATING -> "创建中"
    HostLifecycleState.UNINITIALIZED -> "未初始化"
    HostLifecycleState.CLOSING -> "重建中"
    HostLifecycleState.RENDERER_GONE -> "渲染异常中断"
    HostLifecycleState.CLOSED -> "已关闭"
}

internal fun diagnosticStepLabelZh(step: String): String = when (step.lowercase(Locale.ROOT)) {
    "dns" -> "域名解析"
    "tcp_tls" -> "网络连接与加密"
    "auth_models" -> "鉴权与模型列表"
    "generation_probe" -> "生成探测"
    else -> step
}

internal fun displaySizeLabelZh(raw: String): String = when (raw.lowercase(Locale.ROOT)) {
    "small" -> "紧凑"
    "large" -> "宽幅"
    else -> "适中"
}

internal fun formatBytesZh(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.getDefault(), "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

internal fun formatDecimal(value: Double?): String =
    if (value == null) "" else String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')

internal fun formatFloat(value: Float, digits: Int = 2): String =
    String.format(Locale.US, "%.${digits}f", value)
