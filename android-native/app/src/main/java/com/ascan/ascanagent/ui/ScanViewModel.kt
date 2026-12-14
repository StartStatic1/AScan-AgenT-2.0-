package com.ascan.ascanagent.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.media.AudioAttributes
import android.media.SoundPool
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ascan.ascanagent.R
import com.ascan.ascanagent.ScanService
import com.ascan.ascanagent.data.AppConfig
import com.ascan.ascanagent.data.AtkMode
import com.ascan.ascanagent.data.ComboMode
import com.ascan.ascanagent.data.ComboSlot
import com.ascan.ascanagent.data.Credential
import com.ascan.ascanagent.data.Hit
import com.ascan.ascanagent.data.HitStorage
import com.ascan.ascanagent.data.LicenseManager
import com.ascan.ascanagent.data.ProbeResult
import com.ascan.ascanagent.data.RemoteVersion
import com.ascan.ascanagent.data.ScanOrder
import com.ascan.ascanagent.data.ScanStats
import com.ascan.ascanagent.data.ScannerEngine
import com.ascan.ascanagent.data.ServerStatus
import com.ascan.ascanagent.data.UpdateChecker
import com.ascan.ascanagent.data.XtreamApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicInteger

class ScanViewModel(app: Application) : AndroidViewModel(app) {

    private val engine = ScannerEngine()

    // Som de tiro quando acha hit (res/raw/tiro_14.mp3).
    private val hitSoundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(4)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .build()
    private val hitSoundId: Int =
        hitSoundPool.load(app, R.raw.tiro_14, 1)
    @Volatile private var hitSoundLoaded = false
    @Volatile private var lastHitSoundAt = 0L

    init {
        // SoundPool carrega async: hit antes do load tocaria silencio.
        hitSoundPool.setOnLoadCompleteListener { _, _, status ->
            if (status == 0) hitSoundLoaded = true
        }
    }

    private fun playHitSound() {
        val now = System.currentTimeMillis()
        if (!hitSoundLoaded) return
        if (now - lastHitSoundAt < 250) return // hits em rajada nao viram metralhadora
        lastHitSoundAt = now
        runCatching { hitSoundPool.play(hitSoundId, 1f, 1f, 1, 0, 1f) }
    }

    private val prefs = app.getSharedPreferences("ascan_prefs", Context.MODE_PRIVATE)

    /** Lista dinamica de servidores (antes eram 5 campos fixos). */
    val servers: SnapshotStateList<String> = mutableStateListOf()

    var threads by mutableStateOf("20")
    var mode by mutableStateOf(AtkMode.ADAPTATIVO)
    var scanOrder by mutableStateOf(ScanOrder.SEQUENCIAL)
    var comboMode by mutableStateOf(ComboMode.FILA)
    var scannerNick by mutableStateOf("")

    /** Nomes dos combos online que estavam carregados (p/ restaurar). */
    private var savedOnlineCombos: List<String> = emptyList()

    var loadedCombos by mutableStateOf<List<ComboSlot>>(emptyList())
    val comboCount: Int get() = loadedCombos.sumOf { it.items.size }
    val comboName: String
        get() = when {
            loadedCombos.isEmpty() -> ""
            loadedCombos.size == 1 -> loadedCombos[0].name
            else -> "${loadedCombos.size} combos"
        }

    var comboList by mutableStateOf<List<Pair<String, String>>>(emptyList())
    var selectedCombo by mutableStateOf("")
    var comboSource by mutableStateOf("")

    var proxyCount by mutableStateOf(0)
    var proxyLoading by mutableStateOf(false)
    private var proxies: List<String> = emptyList()

    var running by mutableStateOf(false)
    var paused by mutableStateOf(false)
    var probing by mutableStateOf(false)
    var stats by mutableStateOf(ScanStats())
    var ranking by mutableStateOf<List<ServerStatus>>(emptyList())
    var probeResults by mutableStateOf<List<ProbeResult>>(emptyList())
    var hits = mutableStateListOf<Hit>()
    var logs = mutableStateListOf<String>()
    var statusText by mutableStateOf("Pronto")
    var lastM3u by mutableStateOf("")
    var loadingCombo by mutableStateOf(false)
    var updateInfo by mutableStateOf<RemoteVersion?>(null)
    var showUpdate by mutableStateOf(false)
    var downloadProgress by mutableStateOf(-1)
    var downloadError by mutableStateOf("")

    // ------------------------------------------------------------------
    // Blindagem: gate de licenca. O app so abre a tela principal com
    // licenca ativa conferida no servidor (revalidacao ao abrir +
    // periodica + heartbeat). Sem licenca = tela de ativacao (so codigo).
    // ------------------------------------------------------------------
    enum class LicenseGate { CHECKING, NEED_ACTIVATION, ACTIVE, UPDATE_REQUIRED }

    var licenseGate by mutableStateOf(LicenseGate.CHECKING)
    var licenseMessage by mutableStateOf("")
    var licenseInfo by mutableStateOf<LicenseManager.LicenseInfo?>(null)
    var activating by mutableStateOf(false)
    private var periodicJob: kotlinx.coroutines.Job? = null
    private var licensedBootDone = false

    val isLicensed: Boolean get() = licenseGate == LicenseGate.ACTIVE

    var showProxyPaste by mutableStateOf(false)
    var proxyPasteText by mutableStateOf("")

    init {
        loadPrefs()
        engine.onStats = { s ->
            viewModelScope.launch(Dispatchers.Main.immediate) { stats = s }
        }
        engine.onHit = { h ->
            playHitSound()
            viewModelScope.launch(Dispatchers.Main.immediate) {
                try {
                    hits.add(0, h)
                    if (hits.size > 200) hits.removeAt(hits.lastIndex)
                    lastM3u = h.m3u
                    log("[HIT] (${h.server}) ${h.user}:${h.pass}")
                } catch (_: Exception) {
                }
            }
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val path = HitStorage.save(getApplication(), h)
                    viewModelScope.launch(Dispatchers.Main.immediate) {
                        if (path.isNotBlank()) log("Salvo: ${path.substringAfterLast('/')}")
                        else log("Hit OK (pasta app)")
                    }
                } catch (_: Exception) {
                }
            }
        }
        engine.onLog = { msg ->
            viewModelScope.launch(Dispatchers.Main.immediate) { log(msg) }
        }
        engine.onServerStatus = { list ->
            viewModelScope.launch(Dispatchers.Main.immediate) { ranking = list }
        }
        engine.onFinished = {
            viewModelScope.launch(Dispatchers.Main.immediate) {
                running = false
                paused = false
                statusText = "Parado"
                ScanService.stop(getApplication())
                sendHeartbeat()
            }
        }
        revalidateOnOpen()
    }

    // ------------------------------------------------------------------
    // Licenca: ativacao, revalidacao (abrir + periodica) e heartbeat
    // ------------------------------------------------------------------

    /** Ao abrir: revalida no servidor antes de liberar qualquer recurso. */
    fun revalidateOnOpen() {
        licenseGate = LicenseGate.CHECKING
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                LicenseManager.validate(getApplication())
            }
            applyLicenseResult(result)
        }
    }

    /** Tela de ativacao: so o codigo (servidor embutido, nao editavel). */
    fun activate(code: String) {
        if (activating) return
        activating = true
        licenseMessage = ""
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                LicenseManager.activate(getApplication(), code)
            }
            activating = false
            applyLicenseResult(result)
        }
    }

    private fun applyLicenseResult(result: LicenseManager.LicenseResult) {
        when (result.status) {
            LicenseManager.Status.ACTIVE -> {
                licenseInfo = result.info
                licenseMessage = ""
                licenseGate = LicenseGate.ACTIVE
                result.update?.let { upd ->
                    if (UpdateChecker.isNewer(upd.version)) {
                        updateInfo = upd
                        if (upd.force) {
                            // Atualizacao obrigatoria: sem "Depois".
                            showUpdate = false
                            licenseGate = LicenseGate.UPDATE_REQUIRED
                            stopScanForLicense()
                        } else {
                            showUpdate = true
                        }
                    }
                }
                if (!licensedBootDone) {
                    licensedBootDone = true
                    refreshCombos()
                    checkUpdate()
                }
                startPeriodicLicenseLoop()
                sendHeartbeat()
            }
            LicenseManager.Status.UPDATE_REQUIRED -> {
                licenseInfo = result.info ?: licenseInfo
                updateInfo = result.update?.copy(force = true) ?: updateInfo
                showUpdate = false
                licenseMessage = result.message
                licenseGate = LicenseGate.UPDATE_REQUIRED
                stopScanForLicense()
            }
            LicenseManager.Status.NEED_ACTIVATION,
            LicenseManager.Status.BAD_SIGNATURE,
            LicenseManager.Status.OFFLINE_EXPIRED -> {
                licenseInfo = null
                licenseMessage = result.message
                licenseGate = LicenseGate.NEED_ACTIVATION
                licensedBootDone = false
                periodicJob?.cancel()
                periodicJob = null
                stopScanForLicense()
                // Recurso licenciado nao fica na mao de quem perdeu a licenca.
                loadedCombos = loadedCombos.filter { it.source != "online" }
                comboList = emptyList()
                proxies = emptyList()
                proxyCount = 0
                clearProxyCache()
                savePrefs()
            }
        }
    }

    private fun stopScanForLicense() {
        if (running) {
            engine.stop()
            running = false
            paused = false
            statusText = "Parado"
            try { ScanService.stop(getApplication()) } catch (_: Exception) {}
        }
    }

    /**
     * Loop enquanto o app estiver aberto: heartbeat a cada 30s
     * (escaneando ou nao, com contadores; janela de "ativo" do painel
     * e 90s) e revalidacao completa a cada 5 min. Revogou/venceu no painel -> volta pra ativacao,
     * mesmo no meio de um scan.
     */
    private fun startPeriodicLicenseLoop() {
        if (periodicJob?.isActive == true) return
        periodicJob = viewModelScope.launch {
            var tick = 0
            while (true) {
                delay(30_000)
                if (licenseGate != LicenseGate.ACTIVE) break
                tick++
                if (tick % 10 == 0) {
                    val result = withContext(Dispatchers.IO) {
                        LicenseManager.validate(getApplication())
                    }
                    // Falha de rede dentro da carencia volta ACTIVE;
                    // fora dela, OFFLINE_EXPIRED trava (apply cuida).
                    applyLicenseResult(result)
                    if (licenseGate != LicenseGate.ACTIVE) break
                } else {
                    sendHeartbeat()
                }
            }
        }
    }

    /**
     * Telemetria: escaneando/pausado + contadores da sessao.
     * O IP e registrado pelo servidor a partir da conexao.
     */
    fun sendHeartbeat() {
        if (!LicenseManager.hasToken(getApplication())) return
        val counters = LicenseManager.Counters(
            // So o host do 1o servidor alvo, sem credencial/path.
            targetHost = currentServers().firstOrNull()
                ?.substringAfter("@")?.substringBefore("/") ?: "",
            scanSeconds = stats.elapsedSec,
            checks = stats.checks,
            hits = stats.hits,
            unlimited = stats.unlimited,
            errors403 = stats.errors403,
            errors429 = stats.errors429,
            timeouts = stats.timeouts,
            cpm = stats.cpm,
            servers = currentServers().size,
            comboLines = comboCount,
            proxies = proxyCount,
            threads = threads.toIntOrNull() ?: 0
        )
        val scanning = running && !paused
        val isPaused = running && paused
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                LicenseManager.heartbeat(getApplication(), scanning, isPaused, counters)
            } ?: return@launch
            if (result.status != LicenseManager.Status.ACTIVE) {
                applyLicenseResult(result)
            } else {
                licenseInfo = result.info ?: licenseInfo
                result.update?.let { upd ->
                    if (UpdateChecker.isBelowMin(upd)) applyLicenseResult(
                        LicenseManager.LicenseResult(
                            LicenseManager.Status.UPDATE_REQUIRED,
                            upd.message,
                            info = licenseInfo,
                            update = upd
                        )
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Persistencia da configuracao (antes tudo se perdia ao fechar o app).
    // Salva servidores, threads, modo, ordem, modo de combo, apelido e os
    // combos ONLINE carregados (que sao baixados de novo na abertura).
    // ------------------------------------------------------------------

    fun loadPrefs() {
        val savedServers = prefs.getStringSet("servers", null)?.toList().orEmpty()
        servers.clear()
        servers.addAll(savedServers.take(10))
        if (servers.isEmpty()) servers.add("")
        threads = prefs.getString("threads", "20") ?: "20"
        mode = runCatching { AtkMode.valueOf(prefs.getString("mode", AtkMode.ADAPTATIVO.name) ?: "") }
            .getOrDefault(AtkMode.ADAPTATIVO)
        scanOrder = runCatching { ScanOrder.valueOf(prefs.getString("order", ScanOrder.SEQUENCIAL.name) ?: "") }
            .getOrDefault(ScanOrder.SEQUENCIAL)
        comboMode = runCatching { ComboMode.valueOf(prefs.getString("combo_mode", ComboMode.FILA.name) ?: "") }
            .getOrDefault(ComboMode.FILA)
        scannerNick = prefs.getString("nick", "") ?: ""
        savedOnlineCombos = prefs.getStringSet("online_combos", null)?.toList().orEmpty()
        // Proxies: restaura a ultima lista boa p/ nao abrir zerado.
        val cachedProxies = loadProxyCache()
        if (cachedProxies.isNotEmpty()) {
            proxies = cachedProxies
            proxyCount = cachedProxies.size
        }
    }

    fun savePrefs() {
        prefs.edit()
            .putStringSet("servers", servers.map { it.trim() }.filter { it.isNotEmpty() }.toSet())
            .putString("threads", threads)
            .putString("mode", mode.name)
            .putString("order", scanOrder.name)
            .putString("combo_mode", comboMode.name)
            .putString("nick", scannerNick)
            .putStringSet(
                "online_combos",
                loadedCombos.filter { it.source == "online" }.map { it.name }.toSet()
            )
            .apply()
    }

    override fun onCleared() {
        runCatching { hitSoundPool.release() }
        savePrefs()
        super.onCleared()
    }

    fun addServer() {
        if (servers.size < 10) {
            servers.add("")
            savePrefs()
        } else log("Máximo 10 servidores")
    }

    fun removeServer(index: Int) {
        if (index !in servers.indices) return
        servers.removeAt(index)
        if (servers.isEmpty()) servers.add("")
        savePrefs()
    }

    fun checkUpdate() {
        if (!isLicensed) return
        viewModelScope.launch {
            val remote = withContext(Dispatchers.IO) {
                UpdateChecker.fetch(getApplication())
            } ?: return@launch
            when {
                UpdateChecker.isBelowMin(remote) || (remote.force && UpdateChecker.isNewer(remote.version)) -> {
                    // Abaixo da minima: trava o app ate atualizar.
                    updateInfo = remote.copy(force = true)
                    showUpdate = false
                    licenseGate = LicenseGate.UPDATE_REQUIRED
                    stopScanForLicense()
                }
                UpdateChecker.isNewer(remote.version) -> {
                    updateInfo = remote
                    showUpdate = true
                    log("Update: ${remote.version} \u2014 ${remote.message}")
                }
            }
        }
    }

    fun dismissUpdate() {
        // Update forcado / abaixo da minima nao se dispensa.
        if (updateInfo?.force == true) return
        if (licenseGate == LicenseGate.UPDATE_REQUIRED) return
        showUpdate = false
        downloadProgress = -1
        downloadError = ""
    }

    fun applyUpdate() {
        val info = updateInfo ?: return
        if (info.apkUrl.isBlank()) {
            // Veio so o aviso de versao minima (426/revalidacao): buscar
            // o apk_url no recurso de update licenciado antes de baixar.
            viewModelScope.launch {
                downloadProgress = 0
                downloadError = ""
                val fetched = withContext(Dispatchers.IO) {
                    UpdateChecker.fetch(getApplication())
                }
                if (fetched == null || fetched.apkUrl.isBlank()) {
                    downloadProgress = -2
                    downloadError = "Atualizacao ainda nao publicada no servidor"
                } else {
                    updateInfo = fetched.copy(force = info.force)
                    downloadProgress = -1
                    applyUpdate()
                }
            }
            return
        }
        viewModelScope.launch {
            downloadProgress = 0
            downloadError = ""
            val err = withContext(Dispatchers.IO) {
                UpdateChecker.downloadAndInstall(getApplication(), info.apkUrl, info.sha256) { p ->
                    viewModelScope.launch(Dispatchers.Main.immediate) { downloadProgress = p }
                }
            }
            if (err != null) {
                downloadProgress = -2
                downloadError = err
                log("Update falhou: $err")
            } else {
                downloadProgress = 100
                log("APK baixado \u2014 confirme a instala\u00e7\u00e3o")
                showUpdate = false
            }
        }
    }

    fun log(msg: String) {
        logs.add(0, msg)
        if (logs.size > 80) logs.removeAt(logs.lastIndex)
    }

    fun currentServers(): List<String> =
        servers
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { XtreamApi.normServer(it) }
            .distinct()

    fun testServers() {
        // Mantem o texto como digitado (com http://) p/ o probe respeitar
        // o esquema; currentServers() apagava o esquema e o teste ia de
        // https num servidor http-only e pendurava.
        val servers = this.servers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (servers.isEmpty()) {
            log("Informe ao menos 1 servidor")
            return
        }
        if (running || probing) return
        val testCred = loadedCombos.firstOrNull()?.items?.firstOrNull()
        viewModelScope.launch {
            probing = true
            statusText = "Testando servidor..."
            val startedAt = System.currentTimeMillis()
            log("Testando ${servers.size} servidor(es)... (max ~12s)" +
                if (testCred != null) " com login" else "")
            try {
                val results = kotlinx.coroutines.withTimeoutOrNull(20_000) {
                    withContext(Dispatchers.IO) {
                        servers.map { host ->
                            async {
                                try { XtreamApi.probeServer(host, cred = testCred) }
                                catch (e: Exception) {
                                    ProbeResult(XtreamApi.normServer(host), "OFF",
                                        e.javaClass.simpleName)
                                }
                            }
                        }.awaitAll()
                    }
                } ?: servers.map {
                    ProbeResult(XtreamApi.normServer(it), "TIMEOUT", "sem resposta (teto 20s)")
                }
                probeResults = results
                ranking = results.map {
                    ServerStatus(host = it.host, state = it.state, hits = 0, detail = it.detail)
                }
                results.forEach { r ->
                    val icon = when (r.state) {
                        "ONLINE" -> "\ud83d\udfe2"
                        "PROT" -> "\ud83d\udfe0"
                        "TIMEOUT" -> "\ud83d\udfe1"
                        "HTTP" -> "\ud83d\udd35"
                        else -> "\ud83d\udd34"
                    }
                    log("$icon ${r.host} \u2192 ${r.state} (${r.detail})")
                }
                val secs = (System.currentTimeMillis() - startedAt) / 1000
                statusText = results.firstOrNull()?.let { "${it.state} (${secs}s)" } ?: "Pronto"
            } catch (e: Exception) {
                log("Teste falhou: ${e.javaClass.simpleName}")
                statusText = "Erro no teste"
            } finally {
                // Nunca deixar o botao girando p/ sempre.
                probing = false
            }
        }
    }

    fun refreshCombos() {
        if (!isLicensed) return
        viewModelScope.launch {
            loadingCombo = true
            try {
                val list = withContext(Dispatchers.IO) {
                    XtreamApi.listOnlineCombos(getApplication())
                }
                comboList = list
                if (selectedCombo.isEmpty() && list.isNotEmpty()) selectedCombo = list.first().first
                if (list.isEmpty()) log("Combos online: servidor nao entregou a lista (licenca/rede?)")
                else log("Combos online: ${list.size} disponiveis")
            } catch (e: Exception) {
                log("Combos online falhou: ${e.javaClass.simpleName}")
            } finally {
                loadingCombo = false
            }
            restoreOnlineCombos()
        }
    }

    /** Baixa de novo os combos online que estavam carregados antes de fechar. */
    private fun restoreOnlineCombos() {
        val names = savedOnlineCombos
        if (names.isEmpty()) return
        savedOnlineCombos = emptyList()
        viewModelScope.launch {
            loadingCombo = true
            try {
            for (name in names) {
                if (loadedCombos.size >= AppConfig.MAX_COMBOS) break
                if (loadedCombos.any { it.name == name }) continue
                val item = comboList.find { it.first == name } ?: continue
                val text = LicenseManager.cachedComboText(item.first)
                    ?: withContext(Dispatchers.IO) {
                        LicenseManager.getLicensedText(getApplication(), item.second, 60)
                    }
                if (text != null) {
                    // Parse FORA da thread principal: na tela ele travava
                    // e o Android fechava o app.
                    val items = withContext(Dispatchers.IO) { XtreamApi.parseCombo(text) }
                    applyComboParsed(items, item.first, "online")
                }
            }
            } finally {
                loadingCombo = false
            }
        }
    }

    fun loadSelectedCombo() {
        if (loadingCombo) { log("Aguarde o combo atual terminar"); return }
        if (!isLicensed) { log("Licenca inativa"); return }
        val item = comboList.find { it.first == selectedCombo } ?: return
        viewModelScope.launch {
            loadingCombo = true
            try {
            val text = LicenseManager.cachedComboText(item.first)
                ?: withContext(Dispatchers.IO) {
                    LicenseManager.getLicensedText(getApplication(), item.second, 60)
                }
            if (text != null) {
                val items = withContext(Dispatchers.IO) { XtreamApi.parseCombo(text) }
                if (items.isEmpty()) log("Combo vazio ou invalido")
                else applyComboParsed(items, item.first, "online")
            } else log("Falha ao baixar combo")
            } catch (e: Exception) {
                log("Falha ao baixar combo: ${e.javaClass.simpleName}")
            } finally {
                loadingCombo = false
            }
        }
    }

    fun loadComboFromUri(uri: Uri) {
        if (loadingCombo) { log("Aguarde o combo atual terminar"); return }
        viewModelScope.launch {
            loadingCombo = true
            try {
            log("Lendo combo do celular...")
            val result = withContext(Dispatchers.IO) {
                try {
                    val cr = getApplication<Application>().contentResolver
                    var displayName = "combo_local.txt"
                    cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) displayName = c.getString(idx) ?: displayName
                        }
                    }
                    var list: List<Credential> = emptyList()
                    cr.openInputStream(uri)?.use { input ->
                        BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { br ->
                            // Streaming linha a linha (sem readText do
                            // arquivo inteiro na memoria).
                            list = XtreamApi.parseComboLines(
                                generateSequence { br.readLine() }
                            )
                        }
                    }
                    list to displayName
                } catch (e: Exception) {
                    emptyList<Credential>() to ("erro: ${e.javaClass.simpleName}")
                }
            }
            val (items, name) = result
            if (items.isEmpty()) log("Combo local vazio ou inv\u00e1lido ($name)")
            else applyComboParsed(items, name, "local")
            } finally {
                loadingCombo = false
            }
        }
    }

    private fun applyComboParsed(items: List<Credential>, name: String, source: String) {
        if (items.isEmpty()) return
        if (loadedCombos.size >= AppConfig.MAX_COMBOS) {
            log("M\u00e1ximo ${AppConfig.MAX_COMBOS} combos. Remova um antes.")
            return
        }
        var finalName = name
        if (loadedCombos.any { it.name == finalName }) {
            finalName = "$name ($source)"
            if (loadedCombos.any { it.name == finalName }) {
                log("Combo \"$name\" j\u00e1 est\u00e1 na lista")
                return
            }
        }
        val slot = ComboSlot(name = finalName, items = items, source = source)
        loadedCombos = loadedCombos + slot
        comboSource = source
        selectedCombo = name
        savePrefs()
        val tag = when (source) {
            "local" -> "\ud83d\udcf1 Local"
            else -> "\u2601 Online"
        }
        log("$tag \u00b7 $finalName \u2014 ${items.size}  (${loadedCombos.size}/${AppConfig.MAX_COMBOS})")
    }

    fun removeCombo(index: Int) {
        if (index !in loadedCombos.indices) return
        val removed = loadedCombos[index]
        loadedCombos = loadedCombos.toMutableList().also { it.removeAt(index) }
        savePrefs()
        log("Removido: ${removed.name}")
    }

    fun clearCombo() {
        loadedCombos = emptyList()
        comboSource = ""
        savePrefs()
        log("Combos limpos")
    }

    fun clearHits() {
        hits.clear()
        lastM3u = ""
        log("Hits da tela limpos (arquivos no Download ficam)")
    }

    fun hitsAsText(): String =
        hits.joinToString("\n\n") { it.text.ifBlank { "${it.user}:${it.pass}" } }

    fun hitsUserPass(): String =
        hits.joinToString("\n") { "${it.user}:${it.pass}" }

    private fun parseProxyLine(line: String, defaultScheme: String = "http"): String? {
        val p = line.trim()
        if (p.isEmpty() || p.startsWith("#") || ':' !in p || ' ' in p || p.length > 90) return null
        return when {
            p.startsWith("socks5://", true) || p.startsWith("socks4://", true) ||
                p.startsWith("socks://", true) || p.startsWith("http://", true) ||
                p.startsWith("https://", true) -> p
            defaultScheme == "socks5" -> "socks5://$p"
            else -> "http://$p"
        }
    }

    /**
     * Testa uma amostra dos candidatos e devolve SO os que responderam.
     * Listas publicas de proxy vem com a maioria morta; completar a lista
     * com nao-testados (como era antes) so faz o scan perder tempo.
     * Lotes em paralelo (antes: 6 lotes sequenciais de 100) e timeout de
     * 1,5s — proxy bom responde rapido; o resto so trava a fila.
     * @return (bons, testados)
     */
    private suspend fun testProxyBatch(candidates: List<String>, maxTest: Int = 600): Pair<List<String>, Int> {
        val sample = candidates.distinct().shuffled().take(maxTest)
        if (sample.isEmpty()) return emptyList<String>() to 0
        val done = AtomicInteger(0)
        val good = withContext(Dispatchers.IO) {
            sample.chunked(150).map { chunk ->
                async {
                    val res = chunk.map { px ->
                        async { if (XtreamApi.testProxy(px, 1500)) px else null }
                    }.awaitAll().filterNotNull()
                    val n = done.addAndGet(chunk.size)
                    withContext(Dispatchers.Main) { log("Testando proxies $n/${sample.size}…") }
                    res
                }
            }.awaitAll().flatten()
        }
        return good to sample.size
    }

    /** Ultima lista boa de proxies, p/ mostrar na hora enquanto atualiza. */
    private fun loadProxyCache(): List<String> =
        prefs.getString("proxies_cache", null)
            ?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.distinct()?.take(2000)?.toList().orEmpty()

    private fun saveProxyCache(list: List<String>) {
        prefs.edit().putString("proxies_cache", list.joinToString("\n")).apply()
    }

    private fun clearProxyCache() {
        prefs.edit().remove("proxies_cache").apply()
    }

    /**
     * Proxies online: SOMENTE do servidor licenciado (com token).
     * As listas publicas que o app baixava direto nao existem mais —
     * quem nao tem licenca ativa nao recebe proxy nenhum.
     * O teste de quais estao vivos continua no aparelho (so-online).
     */
    fun loadProxiesOnline() {
        if (!isLicensed) { log("Licenca inativa"); return }
        if (proxyLoading) return
        viewModelScope.launch {
            proxyLoading = true
            val cached = loadProxyCache()
            if (cached.isNotEmpty() && proxies.isEmpty()) {
                proxies = cached
                proxyCount = cached.size
                log("Proxies em cache: $proxyCount (atualizando\u2026)")
            } else {
                log("Baixando proxies do servidor\u2026")
            }
            val lines = withContext(Dispatchers.IO) {
                LicenseManager.fetchProxies(getApplication())
            }
            val raw = lines.mapNotNull { parseProxyLine(it, "http") }
                .distinct().take(8000)
            if (raw.isEmpty()) {
                proxyLoading = false
                log("Servidor nao entregou proxies (licenca/rede?)")
                return@launch
            }
            val (good, tested) = testProxyBatch(raw, 600)
            if (good.isNotEmpty()) {
                proxies = good.distinct().take(2000)
                proxyCount = proxies.size
                saveProxyCache(proxies)
            } else if (proxies.isEmpty()) {
                proxies = emptyList()
                proxyCount = 0
            }
            proxyLoading = false
            val httpN = proxies.count { it.startsWith("http", true) }
            val socksN = proxies.count { it.startsWith("socks", true) }
            log(if (proxyCount > 0) "Proxies OK: $proxyCount bons de $tested testados \u00b7 HTTP $httpN \u00b7 SOCKS $socksN" else "Nenhum proxy passou no teste ($tested testados)")
        }
    }

    fun clearProxies() {
        proxies = emptyList()
        proxyCount = 0
        proxyLoading = false
        clearProxyCache()
        log("Proxies limpos (direto)")
    }

    fun applyProxyPaste(text: String) {
        val found = mutableListOf<String>()
        text.lineSequence().forEach { line ->
            parseProxyLine(line, "http")?.let { found += it }
        }
        showProxyPaste = false
        proxyPasteText = ""
        if (found.isEmpty()) {
            proxies = emptyList()
            proxyCount = 0
            log("Nenhum proxy v\u00e1lido no texto")
            return
        }
        if (proxyLoading) return
        viewModelScope.launch {
            proxyLoading = true
            var tested = 0
            try {
            log("Testando proxies colados (so-online)...")
            val (good, t) = testProxyBatch(found, 600)
            tested = t
            proxies = good.distinct().take(5000)
            proxyCount = proxies.size
            } finally {
                proxyLoading = false
            }
            log(if (proxyCount > 0) "Offline \u00b7 $proxyCount bons de $tested testados" else "Nenhum proxy colado passou no teste ($tested testados)")
        }
    }

    /**
     * Botao "Nuvem": mesma fonte licenciada do botao "Online"
     * (servidor do Botan, com token). Mantido como atalho separado
     * so para nao mudar a tela; as duas vias sao a mesma agora.
     */
    fun loadProxiesFromCloud() = loadProxiesOnline()

    fun start() {
        if (probing) { log("Aguarde o teste de servidor terminar"); return }
        if (!isLicensed) {
            log("Licenca inativa \u2014 ative para escanear")
            return
        }
        val servers = currentServers()
        if (servers.isEmpty()) {
            log("Informe ao menos 1 servidor")
            return
        }
        if (loadedCombos.isEmpty()) {
            log("Carregue ao menos 1 combo (Online ou Celular)")
            return
        }
        val thr = threads.toIntOrNull()?.coerceIn(1, 64) ?: 20
        savePrefs()
        running = true
        paused = false
        statusText = "Rodando"
        hits.clear()
        stats = ScanStats(totalCombo = comboCount, proxies = proxyCount)
        try { ScanService.start(getApplication()) } catch (_: Exception) {}
        engine.start(servers, loadedCombos, thr, mode, proxies, scanOrder, comboMode, scannerNick.trim())
        sendHeartbeat()
    }

    fun togglePause() {
        if (!running) return
        if (paused) {
            engine.resume()
            paused = false
            statusText = "Rodando"
        } else {
            engine.pause()
            paused = true
            statusText = "Pausado"
        }
            sendHeartbeat()
    }

    fun stop() {
        engine.stop()
        running = false
        paused = false
        statusText = "Parado"
        savePrefs()
        try { ScanService.stop(getApplication()) } catch (_: Exception) {}
        sendHeartbeat()
    }
}
