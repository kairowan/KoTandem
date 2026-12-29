package io.kotandem.server.plugin

import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.route.HttpMethod
import io.kotandem.contract.route.httpRoute
import io.kotandem.contract.version.FeatureFlagSnapshot
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.HealthRegistryKey
import io.kotandem.server.application.HealthReport
import io.kotandem.server.application.LiveSyncHubKey
import io.kotandem.server.application.createApplicationPlugin
import kotlinx.serialization.Serializable

/** 开发台快照中展示的脱敏审计条目摘要。 */
@Serializable
data class DevAuditSummary(
    val action: String,
    val result: String,
    val targetType: String? = null,
)

/** 开发台 `GET /_dev/snapshot` 返回的全栈运行态聚合视图。 */
@Serializable
data class DevStudioSnapshot(
    val environment: String,
    val host: String,
    val port: Int,
    val health: HealthReport? = null,
    val liveTopics: List<String> = emptyList(),
    val flags: FeatureFlagSnapshot? = null,
    val minimumAppVersion: String? = null,
    val latestAppVersion: String? = null,
    val recentCalls: List<RecordedCall> = emptyList(),
    val recentAudits: List<DevAuditSummary> = emptyList(),
)

/** 开发台快照端点的空请求载体。 */
@Serializable
internal class DevStudioRequest

/** 开发态嵌入式控制台插件配置项；默认严格禁止在 `production` 环境启用。 */
class DevStudioConfig {
    /** 暴露运行态聚合快照的 HTTP GET 路径。 */
    var path: String = "/_dev/snapshot"

    /** 是否同时挂载零外部依赖的嵌入式 HTML 控制台页面。 */
    var enableUi: Boolean = true

    /** 嵌入式 HTML 控制台页面的 HTTP GET 路径。 */
    var uiPath: String = "/_dev"

    /** 是否聚合 [HealthRegistryKey] 健康探针（需同时安装 `HealthPlugin`）。 */
    var includeHealth: Boolean = false

    /** 是否聚合 [LiveSyncHubKey] 活跃主题列表（需同时安装 `LiveSyncPlugin`）。 */
    var includeLiveSync: Boolean = false

    /** 是否聚合 [FeatureFlagsKey] 当前开关快照（需同时安装 `TandemFlagsPlugin`）。 */
    var includeFlags: Boolean = false

    /** 是否聚合 [AppVersionGateKey] 当前版本门禁（需同时安装 `AppVersionGatePlugin`）。 */
    var includeAppVersion: Boolean = false

    /** 是否聚合 [TrafficRecorderKey] 最近调用记录（需同时安装 `TrafficRecorderPlugin`）。 */
    var includeTraffic: Boolean = false

    /** 可选内存审计出口引用，用于在开发台展示最近审计记录。 */
    var auditSink: InMemoryAuditSink? = null
}

/** 开发台配置快照在 DI 容器中的稳定键。 */
val DevStudioConfigKey: ModuleKey<DevStudioConfig> = ModuleKey("kotandem.dev.studio.config")

/**
 * 开发态嵌入式控制台插件：在 `development` / `test` 环境挂载 `GET /_dev/snapshot`，
 * 将健康探针、实时同步主题、功能开关、版本门禁、近期流量录制与审计事件聚合成一份结构化视图；
 * 生产环境（`production`）在离线预检阶段即强制拒绝，确保零生产暴露风险。
 */
val DevStudioPlugin: ApplicationPlugin<DevStudioConfig> = createApplicationPlugin(
    id = "kotandem.dev.studio",
    createConfig = ::DevStudioConfig,
) {
    validate { cfg, pluginCfg ->
        if (cfg.environment == "production") throw InvalidSetting("DEV_STUDIO_ENV")
        fun validateDevPath(candidate: String, settingKey: String) {
            val reserved = candidate == "/health" || candidate.startsWith("/health/") || candidate == "/ready" ||
                candidate == "/metrics" || candidate == "/rpc" || candidate.startsWith("/rpc/") ||
                candidate == "/events" || candidate.startsWith("/events/") ||
                candidate == "/sync" || candidate.startsWith("/sync/")
            if (!candidate.startsWith("/") || reserved || candidate.any { it.isWhitespace() || it.isISOControl() }) {
                throw InvalidSetting(settingKey)
            }
        }
        validateDevPath(pluginCfg.path, "DEV_STUDIO_PATH")
        if (pluginCfg.enableUi) {
            validateDevPath(pluginCfg.uiPath, "DEV_STUDIO_UI_PATH")
            if (pluginCfg.uiPath == pluginCfg.path) throw InvalidSetting("DEV_STUDIO_UI_PATH")
        }
    }
    val capturedCfg = config
    val capturedEnv = configuration.environment
    val capturedHost = server.host
    val capturedPort = server.port
    modules {
        provide(DevStudioConfigKey) { capturedCfg }
    }
    routes { services ->
        val endpoint = procedure<DevStudioRequest, DevStudioSnapshot>(
            name = "kotandem.dev.studio.snapshot",
            policy = RpcMethodPolicy(readOnly = true, anonymous = true),
            route = httpRoute(HttpMethod.GET, capturedCfg.path),
        )
        bindPublic(endpoint) {
            val health = if (capturedCfg.includeHealth) services[HealthRegistryKey].evaluate() else null
            val liveTopics = if (capturedCfg.includeLiveSync) services[LiveSyncHubKey].topicNames().sorted() else emptyList()
            val flags = if (capturedCfg.includeFlags) services[FeatureFlagsKey].snapshot.value else null
            val versions = if (capturedCfg.includeAppVersion) services[AppVersionGateKey].versions.value else null
            val calls = if (capturedCfg.includeTraffic) services[TrafficRecorderKey].snapshot() else emptyList()
            val audits = capturedCfg.auditSink?.snapshot()?.map { event ->
                DevAuditSummary(
                    action = event.action,
                    result = event.result.name.lowercase(),
                    targetType = event.targetType,
                )
            }.orEmpty()
            DevStudioSnapshot(
                environment = capturedEnv,
                host = capturedHost,
                port = capturedPort,
                health = health,
                liveTopics = liveTopics,
                flags = flags,
                minimumAppVersion = versions?.first?.toString(),
                latestAppVersion = versions?.second?.toString(),
                recentCalls = calls,
                recentAudits = audits,
            )
        }
    }
}

/** 渲染零外部依赖的嵌入式 `/_dev` 诊断台 HTML 页面，实时消费指定 [snapshotPath] JSON 快照。 */
fun renderDevStudioHtml(snapshotPath: String = "/_dev/snapshot"): String {
    val safePath = snapshotPath.replace("\\", "\\\\").replace("\"", "\\\"")
    return """
<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>KoTandem Dev Studio</title>
  <style>
    :root { --bg:#090f1d; --card:#111b2e; --border:#1e293b; --text:#e2e8f0; --muted:#94a3b8; --teal:#2dd4bf; --indigo:#818cf8; --rose:#fb7185; }
    * { box-sizing:border-box; }
    body { margin:0; font-family:Inter,-apple-system,BlinkMacSystemFont,"PingFang SC",sans-serif; background:var(--bg); color:var(--text); }
    header { display:flex; align-items:center; justify-content:space-between; padding:16px 24px; border-bottom:1px solid var(--border); background:#0d1526; }
    h1 { margin:0; font-size:18px; display:flex; align-items:center; gap:10px; }
    .pill { font-size:12px; padding:3px 10px; border-radius:999px; background:#0f282c; color:var(--teal); border:1px solid rgba(45,212,191,.4); }
    .controls { display:flex; gap:10px; align-items:center; }
    button { background:#17203a; color:#c7d2fe; border:1px solid rgba(129,140,248,.45); border-radius:8px; padding:6px 12px; cursor:pointer; font-size:13px; }
    button:hover { background:#1e2a4a; }
    main { max-width:1280px; margin:20px auto; padding:0 20px 40px; display:grid; grid-template-columns:repeat(auto-fit,minmax(320px,1fr)); gap:16px; }
    .card { background:var(--card); border:1px solid var(--border); border-radius:14px; padding:16px; }
    .card.wide { grid-column:1 / -1; }
    .card h2 { margin:0 0 12px; font-size:14px; color:var(--teal); text-transform:uppercase; letter-spacing:.04em; }
    .kv { display:flex; justify-content:space-between; padding:6px 0; border-bottom:1px solid rgba(148,163,184,.1); font-size:13px; }
    .mono { font-family:ui-monospace,SFMono-Regular,Menlo,monospace; }
    table { width:100%; border-collapse:collapse; font-size:12.5px; }
    th, td { text-align:left; padding:8px 10px; border-bottom:1px solid rgba(148,163,184,.12); }
    th { color:var(--muted); font-weight:600; }
    .ok { color:var(--teal); } .bad { color:var(--rose); }
    .empty { color:var(--muted); font-size:13px; }
  </style>
</head>
<body>
  <header>
    <h1>KoTandem Dev Studio <span id="envBadge" class="pill">loading...</span></h1>
    <div class="controls">
      <label style="font-size:13px;color:var(--muted)"><input id="autoPoll" type="checkbox" checked /> 自动刷新 (3s)</label>
      <button id="refreshBtn" type="button">立即刷新</button>
    </div>
  </header>
  <main>
    <section class="card"><h2>运行概览</h2><div id="overview" class="empty">加载中...</div></section>
    <section class="card"><h2>健康探针</h2><div id="health" class="empty">未启用</div></section>
    <section class="card"><h2>实时同步主题与开关</h2><div id="topics" class="empty">无数据</div></section>
    <section class="card wide"><h2>近期录制流量（TrafficRecorder）</h2><div id="traffic" class="empty">暂无调用</div></section>
    <section class="card wide"><h2>脱敏审计记录</h2><div id="audits" class="empty">暂无审计记录</div></section>
  </main>
  <script>
    const SNAPSHOT_URL = "$safePath";
    const esc = (v) => String(v ?? "").replace(/[&<>"']/g, (c) => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));
    async function refresh() {
      try {
        const res = await fetch(SNAPSHOT_URL, { cache: "no-store" });
        const data = await res.json();
        document.getElementById("envBadge").textContent = data.environment + " · " + data.host + ":" + data.port;
        document.getElementById("overview").innerHTML =
          '<div class="kv"><span>环境</span><strong class="mono">' + esc(data.environment) + '</strong></div>' +
          '<div class="kv"><span>监听地址</span><strong class="mono">' + esc(data.host + ":" + data.port) + '</strong></div>' +
          '<div class="kv"><span>最低客户端版本</span><span class="mono">' + esc(data.minimumAppVersion || "-") + '</span></div>' +
          '<div class="kv"><span>最新客户端版本</span><span class="mono">' + esc(data.latestAppVersion || "-") + '</span></div>';
        if (data.health) {
          const checks = Object.entries(data.health.checks || {}).map(([k, v]) =>
            '<div class="kv"><span class="mono">' + esc(k) + '</span><span class="' + (v.healthy ? 'ok' : 'bad') + '">' + (v.healthy ? 'HEALTHY' : 'UNHEALTHY') + ' ' + esc(v.detail || '') + '</span></div>'
          ).join("");
          document.getElementById("health").innerHTML = checks || '<div class="ok">Status: ' + esc(data.health.status) + '</div>';
        }
        const topicHtml = (data.liveTopics || []).map((t) => '<span class="pill mono" style="margin:3px;display:inline-block">' + esc(t) + '</span>').join("");
        const flagsHtml = data.flags ? '<pre class="mono" style="font-size:12px;overflow:auto">' + esc(JSON.stringify(data.flags, null, 2)) + '</pre>' : '';
        document.getElementById("topics").innerHTML = (topicHtml || '<div class="empty">无活跃主题</div>') + flagsHtml;
        const calls = data.recentCalls || [];
        document.getElementById("traffic").innerHTML = calls.length ? '<table><thead><tr><th>过程</th><th>状态</th><th>耗时 (ms)</th><th>时间</th></tr></thead><tbody>' +
          calls.map((c) => '<tr><td class="mono">' + esc(c.procedure) + '</td><td class="' + (c.status < 400 ? 'ok' : 'bad') + '">' + esc(c.status) + '</td><td class="mono">' + esc(c.durationMillis) + '</td><td class="mono">' + esc(c.recordedAtMillis) + '</td></tr>').join("") + '</tbody></table>' : '<div class="empty">暂无调用记录</div>';
        const audits = data.recentAudits || [];
        document.getElementById("audits").innerHTML = audits.length ? '<table><thead><tr><th>动作</th><th>结果</th><th>对象类型</th></tr></thead><tbody>' +
          audits.map((a) => '<tr><td class="mono">' + esc(a.action) + '</td><td>' + esc(a.result) + '</td><td class="mono">' + esc(a.targetType || '-') + '</td></tr>').join("") + '</tbody></table>' : '<div class="empty">暂无审计记录</div>';
      } catch (e) {
        document.getElementById("envBadge").textContent = "disconnected";
      }
    }
    document.getElementById("refreshBtn").addEventListener("click", refresh);
    refresh();
    setInterval(() => { if (document.getElementById("autoPoll").checked) refresh(); }, 3000);
  </script>
</body>
</html>
    """.trimIndent()
}
