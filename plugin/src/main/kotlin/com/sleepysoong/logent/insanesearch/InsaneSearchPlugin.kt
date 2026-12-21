package com.sleepysoong.logent.insanesearch

import com.sleepysoong.logent.plugin.LogentPlugin
import com.sleepysoong.logent.plugin.PageRescueService
import com.sleepysoong.logent.plugin.PluginHost
import com.sleepysoong.logent.plugin.PluginService
import com.sleepysoong.logent.plugin.PluginTool
import com.sleepysoong.logent.plugin.WebRescue

/**
 * insane-search 엔진을 플러그인 자산으로 배포하고 `web_fetch` 구조 요청을 맡는 플러그인이에요.
 *
 * 모델에 노출하는 도구는 없어요. 직접 HTTP가 WAF에 막혔을 때 코어가
 * [PageRescueService]로만 호출하고, 엔진 실패는 서비스 `Result` 실패로 돌려줘요.
 */
class InsaneSearchPlugin : LogentPlugin, PageRescueService {
    override val id: String = "com.sleepysoong.logent.insane-search"
    override val name: String = "Insane Search"
    override val version: String = BuildConfig.PLUGIN_VERSION

    // 메타데이터 스캔 시점에는 런타임과 락을 즉시 만들지 않고 첫 호출에서 지연 초기화해요.
    private val runtimeDelegate = lazy { EngineRuntime() }
    private val runtime by runtimeDelegate
    private val providedServices: List<PluginService> = listOf(this)

    override fun tools(): List<PluginTool> = emptyList()

    override fun services(): List<PluginService> = providedServices

    override suspend fun ensureReady(host: PluginHost): Result<Unit> = runtime.ensureReady(host)

    override fun onSessionReset() {
        if (runtimeDelegate.isInitialized()) runtime.reset()
    }

    override suspend fun fetchPage(
        url: String,
        maxChars: Int,
        timeoutSeconds: Int,
    ): Result<WebRescue> = runtime.fetchPage(url, maxChars, timeoutSeconds)
}
