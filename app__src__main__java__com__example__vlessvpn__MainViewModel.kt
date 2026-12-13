package com.example.vlessvpn

import android.app.Application
import android.net.TrafficStats
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val appCtx: Application = app
    private val storage = Storage(app)

    var profiles by mutableStateOf(storage.profiles()); private set
    var selected by mutableIntStateOf(storage.selected); private set
    var busy by mutableStateOf(false); private set
    var progress by mutableStateOf<String?>(null); private set
    var message by mutableStateOf<String?>(null)
    var accepted by mutableStateOf(storage.termsAccepted); private set
    var catFilter by mutableIntStateOf(0); private set
    var splitMode by mutableIntStateOf(storage.splitMode); private set
    var splitApps by mutableStateOf(storage.splitApps); private set
    var apps by mutableStateOf<List<AppInfo>>(emptyList()); private set

    // Трафик (по данным системы для процесса приложения — это обмен с VPN-сервером)
    var sessionRx by mutableLongStateOf(0L); private set
    var sessionTx by mutableLongStateOf(0L); private set
    var speedRx by mutableLongStateOf(0L); private set
    var speedTx by mutableLongStateOf(0L); private set
    var totalRx by mutableLongStateOf(storage.totalRx); private set
    var totalTx by mutableLongStateOf(storage.totalTx); private set
    private var baseRx = -1L
    private var baseTx = 0L
    private var lastRx = 0L
    private var lastTx = 0L
    private var saveTick = 0

    init {
        viewModelScope.launch {
            apps = withContext(Dispatchers.IO) {
                try { Apps.load(getApplication()) } catch (e: Exception) { emptyList() }
            }
        }
        startMonitor()
        if (accepted && !storage.autoLoaded) autoSetup()
    }

    private fun startMonitor() {
        viewModelScope.launch {
            while (true) {
                delay(1000)
                tick()
            }
        }
    }

    private fun tick() {
        val connected = VpnState.status.value == VpnStatus.CONNECTED
        val uid = android.os.Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        if (!connected || rx < 0 || tx < 0) {
            if (baseRx >= 0) {
                storage.totalRx = totalRx
                storage.totalTx = totalTx
                baseRx = -1
            }
            speedRx = 0
            speedTx = 0
            return
        }
        if (baseRx < 0) {
            baseRx = rx
            baseTx = tx
            lastRx = rx
            lastTx = tx
        }
        val dRx = (rx - lastRx).coerceAtLeast(0)
        val dTx = (tx - lastTx).coerceAtLeast(0)
        lastRx = rx
        lastTx = tx
        sessionRx = (rx - baseRx).coerceAtLeast(0)
        sessionTx = (tx - baseTx).coerceAtLeast(0)
        speedRx = dRx
        speedTx = dTx
        totalRx += dRx
        totalTx += dTx
        saveTick++
        if (saveTick % 10 == 0) {
            storage.totalRx = totalRx
            storage.totalTx = totalTx
        }
    }

    fun resetTraffic() {
        totalRx = 0
        totalTx = 0
        sessionRx = 0
        sessionTx = 0
        storage.totalRx = 0
        storage.totalTx = 0
        baseRx = -1
    }

    fun acceptTerms() {
        accepted = true
        storage.termsAccepted = true
        if (!storage.autoLoaded) autoSetup()
    }

    private fun poolOf(): List<Profile> = profiles.filter { catFilter == 0 || it.cat == catFilter || it.cat == Defaults.CAT_OWN }

    private fun bestIndex(): Int {
        val inCat = profiles.withIndex().filter { catFilter == 0 || it.value.cat == catFilter || it.value.cat == Defaults.CAT_OWN }
        return inCat.filter { it.value.ping >= 0 }.minByOrNull { it.value.ping }?.index
            ?: inCat.firstOrNull()?.index
            ?: 0
    }

    /** 0 = все, 1 = против Б.С., 2 = против Ч.С. */
    fun chooseCat(cat: Int) {
        catFilter = cat
        storage.catFilter = cat
        val cur = profiles.getOrNull(selected)
        if (cat != 0 && cur?.cat != cat) select(bestIndex())
    }

    /** Загружает все источники, проверяет пингом и оставляет лучшие серверы каждой категории. */
    private suspend fun loadServers(viaYandex: Boolean = false): Boolean {
        progress = if (viaYandex) "Загружаю серверы через Яндекс Переводчик…" else "Загружаю списки серверов…"
        val remote = withContext(Dispatchers.IO) { RemoteSources.load(storage) }
        val all = (Defaults.SOURCES + remote + storage.customSubs.map { Src(it, Defaults.CAT_OWN) })
            .distinctBy { it.url }
        // Через переводчик грузим только списки для белых списков — они нужны, когда интернет глушат
        val sources = if (viaYandex) all.filter { it.cat == Defaults.CAT_WL } else all
        val fetched = withContext(Dispatchers.IO) {
            coroutineScope {
                val gate = Semaphore(12)
                sources.map { s ->
                    async {
                        gate.withPermit {
                            runCatching {
                                Subscription.fetchWithFallback(s, viaYandex).map { it.copy(cat = s.cat, auto = true) }
                            }.getOrDefault(emptyList())
                        }
                    }
                }.awaitAll().flatten()
            }
        }
        val usable = fetched.filter { it.supported() }.distinctBy { it.key() }
        if (usable.isEmpty()) {
            message = if (storage.customSubs.isEmpty()) "Добавьте ссылку подписки на вкладке «Серверы»" else "Не удалось загрузить подписку. Проверьте ссылку и интернет."
            return false
        }
        val candidates = usable.groupBy { it.cat }
            .flatMap { (_, l) -> l.shuffled().take(Defaults.MAX_PER_CAT) }
        progress = "Проверяю серверы…"
        val checked = Pinger.pingAll(candidates) { d, t -> progress = "Проверка серверов: $d из $t" }
        val alive = checked.filter { it.ping >= 0 }
        if (alive.isEmpty()) {
            message = "Ни один сервер не ответил. Попробуйте позже."
            return false
        }
        val best = alive.groupBy { it.cat }
            .flatMap { (_, l) -> l.sortedBy { it.ping }.take(Defaults.KEEP_PER_CAT) }
            .sortedWith(compareBy({ it.cat }, { it.ping }))
        val manual = profiles.filter { !it.auto }
        // При загрузке только Б.С.-списков остальные найденные ранее серверы не трогаем
        val keep = if (viaYandex) profiles.filter { it.auto && it.cat != Defaults.CAT_WL } else emptyList()
        updateProfiles(manual + keep + best)
        storage.autoLoaded = true
        val wl = best.count { it.cat == Defaults.CAT_WL }
        message = "Найдено рабочих: против Б.С. — $wl, против Ч.С. — ${best.size - wl}"
        return true
    }

    /** Обновление списков; viaYandex = через Яндекс Переводчик (когда интернет глушат). */
    fun autoSetup(viaYandex: Boolean = false) {
        if (busy || !accepted) return
        viewModelScope.launch {
            busy = true
            try {
                if (loadServers(viaYandex)) select(bestIndex())
            } catch (e: Exception) {
                message = "Ошибка: ${e.message}"
            } finally {
                progress = null
                busy = false
            }
        }
    }

    private fun tier(p: Profile): Int = when {
        p.real < 0 -> 9
        catFilter == Defaults.CAT_WL -> 0
        p.yt && p.tg -> 0
        p.yt || p.tg -> 1
        else -> 2
    }

    /** Достаточно ли хорош сервер по результатам сканера для текущей категории. */
    private fun acceptable(p: Profile): Boolean =
        p.real >= 0 && (catFilter == Defaults.CAT_WL || p.yt)

    private fun ranked(list: List<Profile>): List<Profile> =
        list.filter { it.real >= 0 }.sortedWith(compareBy({ tier(it) }, { it.real }))

    private fun mergeScan(res: List<Profile>) {
        val m = res.associateBy { it.key() }
        updateProfiles(
            profiles.map { p ->
                m[p.key()]?.let { p.copy(scanned = true, real = it.real, yt = it.yt, tg = it.tg) } ?: p
            },
        )
    }

    /** Главная кнопка: пинг → сканер обхода блокировок → подключение к лучшему серверу. */
    fun autoConnect(onReady: () -> Unit) {
        if (busy || !accepted) return
        viewModelScope.launch {
            busy = true
            var go = false
            try {
                if (poolOf().isEmpty() && !loadServers()) return@launch
                progress = "Проверка серверов…"
                val tcp = Pinger.pingAll(poolOf()) { d, t -> progress = "Проверка серверов: $d из $t" }
                mergePings(tcp)
                var alive = tcp.filter { it.ping >= 0 }.sortedBy { it.ping }
                if (alive.isEmpty()) {
                    if (!loadServers()) return@launch
                    alive = poolOf().filter { it.ping >= 0 }.sortedBy { it.ping }
                }
                if (alive.isEmpty()) {
                    message = "В этой категории нет работающих серверов."
                    return@launch
                }

                var chosen: Profile? = null
                if (Scanner.available()) {
                    val targets = alive.take(Defaults.SCAN_BATCH * Defaults.SCAN_MAX_BATCHES)
                    var done = 0
                    for (batch in targets.chunked(Defaults.SCAN_BATCH)) {
                        val base = done
                        val res = Scanner.scanAll(appCtx, batch) { d, _ ->
                            progress = "Сканер обхода блокировок: ${base + d} из ${targets.size}"
                        }
                        done += batch.size
                        mergeScan(res)
                        val ok = res.filter { acceptable(it) }
                        if (ok.isNotEmpty()) {
                            chosen = ranked(ok).first()
                            break
                        }
                    }
                    if (chosen == null) {
                        message = "Сканер не нашёл серверов, обходящих блокировки в этой сети. Подключаю самый быстрый по пингу."
                    }
                } else {
                    message = "Сканер недоступен в этой версии ядра — сервер выбран по пингу."
                }

                val pick = chosen ?: alive.first()
                select(profiles.indexOfFirst { it.key() == pick.key() }.coerceAtLeast(0))
                if (chosen != null) message = "Выбран: ${pick.name} (${pick.real} мс)"
                go = true
            } catch (e: Exception) {
                message = "Ошибка: ${e.message}"
            } finally {
                progress = null
                busy = false
            }
            if (go) onReady()
        }
    }

    /** Сканер обхода для лучших по пингу серверов текущей категории. */
    fun scan() {
        if (busy || !accepted) return
        viewModelScope.launch {
            busy = true
            try {
                if (!Scanner.available()) {
                    message = "Сканер недоступен в этой версии ядра"
                    return@launch
                }
                val pool = poolOf()
                val alive = pool.filter { it.ping >= 0 }
                val base = (if (alive.isNotEmpty()) alive else pool).sortedBy { if (it.ping < 0) Int.MAX_VALUE else it.ping }
                val targets = base.take(Defaults.SCAN_BATCH * 2)
                if (targets.isEmpty()) {
                    message = "Нет серверов для проверки"
                    return@launch
                }
                val res = Scanner.scanAll(appCtx, targets) { d, t -> progress = "Сканер обхода блокировок: $d из $t" }
                mergeScan(res)
                message = "Сканер: подошли ${res.count { acceptable(it) }} из ${res.size}"
            } catch (e: Exception) {
                message = "Ошибка: ${e.message}"
            } finally {
                progress = null
                busy = false
            }
        }
    }

    private fun mergePings(checked: List<Profile>) {
        val m = checked.associate { it.key() to it.ping }
        val cur = profiles.getOrNull(selected)?.key()
        updateProfiles(profiles.map { p -> m[p.key()]?.let { p.copy(ping = it) } ?: p })
        select(profiles.indexOfFirst { it.key() == cur }.coerceAtLeast(0))
    }

    /** Повторная проверка пинга всех серверов с сортировкой. */
    fun retest() {
        if (busy || profiles.isEmpty()) return
        viewModelScope.launch {
            busy = true
            try {
                val current = profiles.getOrNull(selected)?.key()
                val res = Pinger.pingAll(profiles) { d, t -> progress = "Проверка серверов: $d из $t" }
                val sorted = res.sortedWith(
                    compareBy({ it.cat }, { if (it.ping < 0) Int.MAX_VALUE else it.ping }),
                )
                updateProfiles(sorted)
                select(sorted.indexOfFirst { it.key() == current }.coerceAtLeast(0))
                message = "Рабочих серверов: ${sorted.count { it.ping >= 0 }} из ${sorted.size}"
            } finally {
                progress = null
                busy = false
            }
        }
    }

    /** Ссылка подписки (http...) добавляется к источникам, vless:// vmess:// trojan:// — как свой сервер. */
    fun add(input: String) {
        val text = input.trim()
        if (text.isEmpty()) return
        if (text.startsWith("http://") || text.startsWith("https://")) {
            // Подписка одна: новая заменяет все прежние
            storage.customSubs = setOf(text)
            storage.autoLoaded = false
            message = "Подписка сохранена"
            autoSetup()
            return
        }
        val parsed = LinkParser.parseMany(text)
        if (parsed.isEmpty()) {
            message = "Не удалось распознать ссылку"
            return
        }
        val known = profiles.map { it.key() }.toSet()
        val fresh = parsed.filter { it.key() !in known }
        updateProfiles(fresh + profiles)
        select(0)
        message = "Добавлено серверов: ${fresh.size}"
    }

    fun select(i: Int) {
        selected = i
        storage.selected = i
    }

    fun delete(i: Int) {
        val list = profiles.toMutableList().also { it.removeAt(i) }
        updateProfiles(list)
        select(selected.coerceIn(0, (list.size - 1).coerceAtLeast(0)))
    }

    /** 0 = выкл, 1 = белый список приложений, 2 = чёрный список приложений. */
    fun chooseMode(mode: Int) {
        splitMode = mode
        storage.splitMode = mode
    }

    fun toggleApp(pkg: String) {
        val next = if (pkg in splitApps) splitApps - pkg else splitApps + pkg
        splitApps = next
        storage.splitApps = next
    }

    fun clearApps() {
        splitApps = emptySet()
        storage.splitApps = emptySet()
    }

    private fun updateProfiles(list: List<Profile>) {
        profiles = list
        storage.saveProfiles(list)
    }
}
