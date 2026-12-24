package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ProxyGroup
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

class ProxyActivity : BaseActivity<ProxyDesign>() {
    override suspend fun main() {
        val mode = withClash { queryOverride(Clash.OverrideSlot.Session).mode }
        val names = withClash { queryProxyGroupNames(uiStore.proxyExcludeNotSelectable) }
        val states = List(names.size) { ProxyState("?") }
        val unorderedStates = names.indices.map { names[it] to states[it] }.toMap()
        val reloadLock = Semaphore(10)

        val design = ProxyDesign(
            this,
            mode,
            names,
            uiStore
        )

        setContentDesign(design)

        // Page reads and manual probes are separate: refreshing a tab never tests a proxy.
        val locks = List(names.size) { Mutex() }
        val snapshots = arrayOfNulls<ProxyGroup>(names.size)
        val indices = names.withIndex().associate { it.value to it.index }

        // The URL-test winner is a candidate, not proof that it carries the
        // stream. Only borrow the path from an unambiguous owning fallback.
        fun pathOwner(index: Int): Int? {
            if (snapshots[index]?.type != "URLTest") return null
            return snapshots.indices.singleOrNull { i ->
                val group = snapshots[i]
                group?.type == "Fallback" && group.mpquicPath != null &&
                        group.proxies.any { it.isGroup && it.name == names[index] }
            }
        }

        suspend fun refresh(index: Int, force: Boolean = false) {
            locks[index].withLock {
                val group = reloadLock.withPermit {
                    withClash { queryProxyGroup(names[index], uiStore.proxySort) }
                }
                val previous = snapshots[index]
                val state = states[index]
                val changed = state.now != group.now
                state.now = group.now

                // Binder's SliceProxyList delegates List but not structural equality.
                if (force || previous == null || previous.type != group.type ||
                    previous.proxies != group.proxies
                ) {
                    design.updateGroup(index, group.proxies, group.type == "Selector", state, unorderedStates)
                    snapshots[index] = group.copy(proxies = group.proxies.toList())
                } else {
                    if (previous.mpquicPath != group.mpquicPath) {
                        snapshots[index] = group.copy(proxies = previous.proxies)
                    }
                    if (changed) design.requestRedrawVisible()
                }
                // A path can change while both the selection and delays stay
                // identical. Never feed this label back into ProxyState.now.
                val page = design.currentPage
                design.showActivePath(snapshots[pathOwner(page) ?: page]?.mpquicPath)
            }
        }

        suspend fun refreshPage(index: Int) {
            refresh(index)
            pathOwner(index)?.let { refresh(it) }
            // Keep the subtitles of linked automatic groups in step with their samples.
            snapshots[index]?.proxies?.forEach { proxy ->
                if (proxy.isGroup && (proxy.type == "Fallback" || proxy.type == "URLTest")) {
                    indices[proxy.name]?.let { refresh(it) }
                }
            }
        }

        var observer: Job? = null
        fun observeDelays() {
            if (!activityStarted || names.isEmpty() || observer?.isActive == true) return
            observer = launch {
                while (isActive) {
                    delay(2000)
                    refreshPage(design.currentPage)
                }
            }
        }

        observeDelays()
        design.requests.send(ProxyDesign.Request.ReloadAll)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> observeDelays()
                        Event.ActivityStop -> observer?.cancel()
                        Event.ProfileLoaded -> {
                            val newNames = withClash {
                                queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
                            }

                            if (newNames != names) {
                                startActivity(ProxyActivity::class.intent)

                                finish()
                            } else if (com.github.kr328.clash.core.BuildConfig.WITH_MPQUIC) {
                                design.requests.trySend(ProxyDesign.Request.ReloadAll)
                            }
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        ProxyDesign.Request.ReLaunch -> {
                            startActivity(ProxyActivity::class.intent)

                            finish()
                        }
                        ProxyDesign.Request.ReloadAll -> {
                            names.indices.forEach { idx ->
                                launch { refresh(idx, force = true) }
                            }
                        }
                        is ProxyDesign.Request.Reload -> {
                            launch { refreshPage(it.index) }
                        }
                        is ProxyDesign.Request.Select -> {
                            locks[it.index].withLock {
                                if (withClash { patchSelector(names[it.index], it.name) }) {
                                    states[it.index].now = it.name
                                    design.requestRedrawVisible()
                                }
                            }
                        }
                        is ProxyDesign.Request.UrlTest -> {
                            launch {
                                try {
                                    withClash { healthCheck(names[it.index]) }
                                    refreshPage(it.index)
                                    val current = design.currentPage
                                    if (current != it.index) refreshPage(current)
                                } finally {
                                    design.finishUrlTest(it.index)
                                }
                            }
                        }
                        is ProxyDesign.Request.PatchMode -> {
                            design.showModeSwitchTips()

                            withClash {
                                val o = queryOverride(Clash.OverrideSlot.Session)

                                o.mode = it.mode

                                patchOverride(Clash.OverrideSlot.Session, o)
                            }
                        }
                    }
                }
            }
        }
    }
}