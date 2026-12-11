package com.nuvio.tank

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

class PhoneConfigServer(
    private val context: Context,
    port: Int = 8765,
    private val onConfigChanged: () -> Unit,
    private val onRemoteCast: (String) -> Unit = {}
) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri

        // 1. Live Player Status JSON (polled by /remote)
        if (session.method == Method.GET && uri == "/api/status") {
            val fallbackVol = TankStorage.getSettings(context).appVolumePercent
            val st = PlayerRemoteBus.getPlayerState(fallbackVol)
            val json = JSONObject()
                .put("active", st.active)
                .put("title", st.title)
                .put("isPlaying", st.isPlaying)
                .put("isLiveTv", st.isLiveTv)
                .put("volumePercent", st.volumePercent)
                .put("positionText", st.positionText)
                .put("canZapChannels", st.canZapChannels)
                .toString()
            return newFixedLengthResponse(Response.Status.OK, "application/json", json)
        }

        // 2. Remote Command API (AJAX from /remote)
        if (session.method == Method.POST && uri == "/api/remote") {
            val files = HashMap<String, String>()
            runCatching { session.parseBody(files) }
            val cmd = session.parameters["cmd"]?.firstOrNull().orEmpty()
            val arg = session.parameters["val"]?.firstOrNull().orEmpty()
            var ok = true
            when (cmd) {
                "play_pause" -> ok = PlayerRemoteBus.playPause()
                "seek" -> ok = PlayerRemoteBus.seekDelta(arg.toLongOrNull() ?: 0L)
                "mute" -> ok = PlayerRemoteBus.toggleMute()
                "zap" -> ok = PlayerRemoteBus.zapChannel(arg.toIntOrNull() ?: 0)
                "volume" -> {
                    val v = (arg.toIntOrNull() ?: 100).coerceIn(0, 200)
                    if (!PlayerRemoteBus.setVolume(v)) {
                        TankStorage.updateSettings(context) { it.copy(appVolumePercent = v) }
                    }
                }
                "search" -> {
                    val mode = session.parameters["mode"]?.firstOrNull() ?: "vod"
                    val q = arg.trim()
                    if (q.isNotBlank()) ok = PlayerRemoteBus.triggerSearch(mode, q)
                }
                else -> ok = false
            }
            return newFixedLengthResponse(
                Response.Status.OK,
                "application/json",
                JSONObject().put("ok", ok).toString()
            )
        }

        // 3. Direct File-Upload Backup Restore (multipart/form-data or raw JSON via NanoHTTPD parseBody)
        if (session.method == Method.POST && uri == "/api/restore") {
            return runCatching {
                val (rawJson, pinParam) = readUploadedJson(session)
                val pin = session.headers["x-backup-pin"]?.trim()
                    ?: pinParam
                    ?: session.parameters["pin"]?.firstOrNull().orEmpty().trim()
                val (ok, msg) = TankStorage.importBackupJson(context, rawJson, pin)
                if (ok) onConfigChanged()
                val status = if (ok) Response.Status.OK else Response.Status.BAD_REQUEST
                newFixedLengthResponse(status, "text/plain", msg)
            }.getOrElse { e ->
                newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "Restore error: ${e.message}")
            }
        }

        // 4. Direct File-Upload Nuvio / Kaptain Collections Import (multipart/form-data or raw JSON)
        if (session.method == Method.POST && uri == "/api/import-collections") {
            return runCatching {
                val (rawJson, _) = readUploadedJson(session)
                val (ok, msg) = TankStorage.importCollectionsJson(context, rawJson)
                if (ok) onConfigChanged()
                val status = if (ok) Response.Status.OK else Response.Status.BAD_REQUEST
                newFixedLengthResponse(status, "text/plain", msg)
            }.getOrElse { e ->
                newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "Import error: ${e.message}")
            }
        }

        // 4b. Direct Phone-Browser YouTube Device Login (Start + Poll)
        if (session.method == Method.POST && uri == "/api/yt-auth-start") {
            val start = YouTubeAuthEngine.startDeviceLoginSync(context)
            val json = JSONObject()
                .put("ok", start.error == null && start.deviceCode.isNotBlank())
                .put("device_code", start.deviceCode)
                .put("user_code", start.userCode)
                .put("verification_url", start.verificationUrl)
                .put("verification_url_complete", start.verificationUrlComplete)
                .put("interval", start.intervalSec)
                .put("error", start.error ?: "")
                .toString()
            return newFixedLengthResponse(Response.Status.OK, "application/json", json)
        }

        if (session.method == Method.POST && uri == "/api/yt-auth-poll") {
            runCatching { session.parseBody(HashMap()) }
            val devCode = session.parameters["device_code"]?.firstOrNull().orEmpty().trim()
            val interval = session.parameters["interval"]?.firstOrNull()?.toIntOrNull() ?: 5
            val res = if (devCode.isBlank()) {
                YouTubePollResult.Failed("Missing device_code")
            } else {
                YouTubeAuthEngine.pollDeviceLoginSync(context, devCode, interval)
            }
            val obj = JSONObject()
            when (res) {
                is YouTubePollResult.Pending -> obj.put("status", "pending")
                is YouTubePollResult.SlowDown -> obj.put("status", "slow_down").put("interval", res.nextIntervalSec)
                is YouTubePollResult.Approved -> {
                    onConfigChanged()
                    obj.put("status", "approved")
                }
                is YouTubePollResult.Failed -> obj.put("status", "failed").put("error", res.reason)
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", obj.toString())
        }

        // 5. Plain or PIN-Encrypted JSON Backup Download
        if (session.method == Method.GET && uri == "/backup.json") {
            val pin = session.parameters["pin"]?.firstOrNull().orEmpty().trim()
            val json = TankStorage.exportBackupJson(context, pin)
            val fname = if (pin.isNotBlank()) "nuvio-tank-backup-encrypted.json" else "nuvio-tank-backup.json"
            return newFixedLengthResponse(Response.Status.OK, "application/json", json).apply {
                addHeader("Content-Disposition", "attachment; filename=\"$fname\"")
            }
        }

        // 6. Dedicated Phone TV Remote & Search Keyboard Page
        if (uri == "/remote") {
            return serveRemotePage(session)
        }

        return serveSetupPage(session)
    }

    /**
     * Reads uploaded JSON safely through NanoHTTPD's `parseBody(files)` so `splitbyte` header
     * buffering is properly reset and large files (like 2.65 MB Kaptain backups) stream via temp files.
     */
    private fun readUploadedJson(session: IHTTPSession, maxBytes: Long = 8L * 1024L * 1024L): Pair<String, String?> {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val pin = session.parameters["pin"]?.firstOrNull()?.trim()

        val tempPaths = mutableListOf<File>()
        try {
            val filePath = files["file"] ?: files["backup_file"] ?: files["collections_file"]
            if (!filePath.isNullOrBlank()) {
                val f = File(filePath)
                tempPaths.add(f)
                if (!f.isFile || f.length() <= 0L) throw IllegalArgumentException("Empty file uploaded")
                if (f.length() > maxBytes) {
                    throw IllegalArgumentException("File exceeds ${maxBytes / (1024 * 1024)} MB safety cap")
                }
                return f.readText(Charsets.UTF_8) to pin
            }

            val postData = files["postData"]
            if (!postData.isNullOrBlank()) {
                val maybeFile = File(postData)
                if (maybeFile.isFile) {
                    tempPaths.add(maybeFile)
                    if (maybeFile.length() > maxBytes) {
                        throw IllegalArgumentException("Payload exceeds ${maxBytes / (1024 * 1024)} MB safety cap")
                    }
                    return maybeFile.readText(Charsets.UTF_8) to pin
                }
                if (postData.length.toLong() > maxBytes) {
                    throw IllegalArgumentException("Payload exceeds ${maxBytes / (1024 * 1024)} MB safety cap")
                }
                return postData to pin
            }

            throw IllegalArgumentException("No JSON file or payload received")
        } finally {
            tempPaths.forEach { runCatching { it.delete() } }
        }
    }

    private fun serveRemotePage(session: IHTTPSession): Response {
        var msg = ""
        var isError = false
        if (session.method == Method.POST) {
            runCatching {
                session.parseBody(HashMap())
                when (session.parameters["action"]?.firstOrNull()) {
                    "remote_cast" -> {
                        val url = session.parameters["cast_url"]?.firstOrNull().orEmpty().trim()
                        if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                            onRemoteCast(url)
                            msg = "Sent to Fire TV Stick!"
                        } else {
                            msg = "URL must start with http:// or https://"
                            isError = true
                        }
                    }
                    "remote_search" -> {
                        val mode = session.parameters["mode"]?.firstOrNull() ?: "vod"
                        val q = session.parameters["query"]?.firstOrNull().orEmpty().trim()
                        if (q.isNotBlank()) {
                            PlayerRemoteBus.triggerSearch(mode, q)
                            msg = "Searching \"$q\" on TV..."
                        }
                    }
                }
            }
        }

        val fallbackVol = TankStorage.getSettings(context).appVolumePercent
        val st = PlayerRemoteBus.getPlayerState(fallbackVol)

        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width,initial-scale=1"/>
              <title>Nuvio Tank Remote</title>
              <style>
                * { box-sizing: border-box; }
                body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; background: #0A0B11; color: #F4F6FA; max-width: 560px; margin: 16px auto; padding: 0 16px 40px; }
                .tabs { display: flex; gap: 8px; margin-bottom: 16px; }
                .tab { flex: 1; text-align: center; text-decoration: none; padding: 10px; border-radius: 8px; font-weight: 700; font-size: 14px; background: #171A27; color: #9DA5B8; border: 1px solid #262B3E; }
                .tab.active { background: #123A44; color: #00E5FF; border-color: #00E5FF; }
                .card { background: #171A27; border: 1px solid #262B3E; padding: 14px; border-radius: 12px; margin-bottom: 14px; }
                h3 { margin: 0 0 10px; font-size: 15px; color: #00E5FF; }
                input, select { width: 100%; padding: 11px; border-radius: 8px; border: 1px solid #2A3045; background: #0F111A; color: #fff; font-size: 15px; }
                button { padding: 11px 14px; border: 0; border-radius: 8px; background: #00E5FF; color: #051318; font-weight: 700; cursor: pointer; font-size: 14px; }
                button.sec { background: #23283B; color: #F4F6FA; border: 1px solid #353D58; }
                .btn-row { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; margin-top: 10px; }
                .btn-row2 { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; margin-top: 8px; }
                .vol-slider { width: 100%; accent-color: #00E5FF; margin: 10px 0; height: 28px; }
                .meta { color: #9DA5B8; font-size: 13px; margin-bottom: 6px; }
                .now-title { font-size: 16px; font-weight: 700; margin-bottom: 4px; }
                .msg { background: ${if (isError) "#451A1A" else "#123B2B"}; border: 1px solid ${if (isError) "#B91C1C" else "#1E6B4B"}; color: ${if (isError) "#FECACA" else "#A7F3D0"}; padding: 10px; border-radius: 8px; margin-bottom: 12px; font-size: 13.5px; }
              </style>
            </head>
            <body>
              <div class="tabs">
                <a class="tab active" href="/remote">📱 TV Remote</a>
                <a class="tab" href="/">⚙ Setup & Addons</a>
              </div>
              ${if (msg.isNotBlank()) "<div class='msg'>${escapeHtml(msg)}</div>" else ""}

              <div class="card">
                <h3>Now Playing</h3>
                <div id="nowTitle" class="now-title">${escapeHtml(if (st.active) st.title else "Idle (Browse Mode)")}</div>
                <div id="nowPos" class="meta">${escapeHtml(if (st.active) st.positionText else "Start a movie, episode, Live TV channel, or YouTube video")}</div>
                <div class="btn-row2">
                  <button onclick="sendCmd('play_pause')">⏯ Play / Pause</button>
                  <button class="sec" onclick="sendCmd('mute')">🔇 Mute / Unmute</button>
                </div>
                <div class="btn-row">
                  <button class="sec" onclick="sendCmd('seek', -30000)">-30s</button>
                  <button class="sec" onclick="sendCmd('seek', -15000)">-15s</button>
                  <button class="sec" onclick="sendCmd('seek', 15000)">+15s</button>
                  <button class="sec" onclick="sendCmd('seek', 30000)">+30s</button>
                </div>
                <div id="zapRow" class="btn-row2" style="display:${if (st.canZapChannels) "grid" else "none"}">
                  <button class="sec" onclick="sendCmd('zap', -1)">◀ Prev Channel</button>
                  <button class="sec" onclick="sendCmd('zap', 1)">Next Channel ▶</button>
                </div>
              </div>

              <div class="card">
                <h3>Bluetooth / App Volume: <span id="volTxt">${st.volumePercent}%</span></h3>
                <input id="volRange" class="vol-slider" type="range" min="0" max="200" step="5" value="${st.volumePercent}" oninput="onVolInput(this.value)" onchange="sendVol(this.value)"/>
                <div class="btn-row">
                  <button class="sec" onclick="setVolPreset(50)">50%</button>
                  <button class="sec" onclick="setVolPreset(100)">100%</button>
                  <button class="sec" onclick="setVolPreset(140)">+40%</button>
                  <button class="sec" onclick="setVolPreset(180)">+80%</button>
                </div>
              </div>

              <div class="card">
                <h3>🔍 Phone Keyboard Search (Sends Straight to TV)</h3>
                <form method="post">
                  <input type="hidden" name="action" value="remote_search"/>
                  <div style="display:flex;gap:8px;margin-bottom:8px">
                    <select name="mode" style="width:42%">
                      <option value="vod">Movies & Series</option>
                      <option value="youtube">YouTube</option>
                    </select>
                    <input type="text" name="query" placeholder="Type title to search..." required/>
                  </div>
                  <button type="submit" style="width:100%">Search on Fire TV</button>
                </form>
              </div>

              <div class="card">
                <h3>▶ Cast URL / YouTube Link to TV</h3>
                <form method="post" style="display:flex;gap:8px">
                  <input type="hidden" name="action" value="remote_cast"/>
                  <input type="text" name="cast_url" placeholder="https://youtu.be/... or direct video URL" required/>
                  <button type="submit">Play</button>
                </form>
              </div>

              <script>
                let volTimer = null;
                function sendCmd(cmd, val) {
                  const body = 'cmd=' + encodeURIComponent(cmd) + (val !== undefined ? '&val=' + encodeURIComponent(val) : '');
                  fetch('/api/remote', { method: 'POST', headers: {'Content-Type':'application/x-www-form-urlencoded'}, body })
                    .then(() => setTimeout(refreshStatus, 250));
                }
                function onVolInput(v) {
                  document.getElementById('volTxt').textContent = v + '%' + (v > 100 ? ' (Boost)' : '');
                  clearTimeout(volTimer);
                  volTimer = setTimeout(() => sendVol(v), 120);
                }
                function sendVol(v) { sendCmd('volume', v); }
                function setVolPreset(v) {
                  document.getElementById('volRange').value = v;
                  onVolInput(v);
                }
                function refreshStatus() {
                  fetch('/api/status').then(r => r.json()).then(st => {
                    document.getElementById('nowTitle').textContent = st.active ? st.title : 'Idle (Browse Mode)';
                    document.getElementById('nowPos').textContent = st.active ? ((st.isPlaying ? '▶ ' : '⏸ ') + st.positionText) : 'Ready for search or playback';
                    document.getElementById('zapRow').style.display = st.canZapChannels ? 'grid' : 'none';
                    document.getElementById('volTxt').textContent = st.volumePercent + '%' + (st.volumePercent > 100 ? ' (Boost)' : '');
                    document.getElementById('volRange').value = st.volumePercent;
                  }).catch(() => {});
                }
                setInterval(refreshStatus, 2500);
              </script>
            </body>
            </html>
        """.trimIndent()

        return newFixedLengthResponse(Response.Status.OK, "text/html", html)
    }

    private fun serveSetupPage(session: IHTTPSession): Response {
        var statusMsg = ""
        var isError = false

        if (session.method == Method.POST) {
            runCatching {
                val files = HashMap<String, String>()
                session.parseBody(files)
                val action = session.parameters["action"]?.firstOrNull()
                when (action) {
                    "remote_cast" -> {
                        val url = session.parameters["cast_url"]?.firstOrNull().orEmpty().trim()
                        if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                            onRemoteCast(url)
                            statusMsg = "Sent to Fire TV Stick player!"
                        } else {
                            statusMsg = "Enter a valid YouTube or direct video URL (http:// or https://)"
                            isError = true
                        }
                    }
                    "nuvio_login" -> {
                        val email = session.parameters["email"]?.firstOrNull().orEmpty()
                        val pass = session.parameters["password"]?.firstOrNull().orEmpty()
                        val res = NuvioCloudSync.signInSync(context, email, pass)
                        statusMsg = res.summary
                        isError = !res.success
                        if (res.success) onConfigChanged()
                    }
                    "nuvio_sync" -> {
                        val res = NuvioCloudSync.syncAllSync(context)
                        statusMsg = res.summary
                        isError = !res.success
                        if (res.success) onConfigChanged()
                    }
                    "nuvio_profile" -> {
                        val idx = session.parameters["profile_idx"]?.firstOrNull()?.toIntOrNull() ?: 1
                        TankStorage.getAccountSession(context)?.let { acc ->
                            TankStorage.saveAccountSession(context, acc.copy(activeProfileIndex = idx))
                            val res = NuvioCloudSync.syncAllSync(context)
                            statusMsg = res.summary
                            isError = !res.success
                            onConfigChanged()
                        }
                    }
                    "nuvio_logout" -> {
                        TankStorage.saveAccountSession(context, null)
                        statusMsg = "Signed out of Nuvio account"
                        onConfigChanged()
                    }
                    "add_addon" -> {
                        val url = session.parameters["url"]?.firstOrNull().orEmpty()
                        if (url.trim().startsWith("http", true) || url.trim().startsWith("stremio://", true)) {
                            val added = TankStorage.addAddon(context, url)
                            statusMsg = "Installed addon: ${added.name} (${added.catalogs.size} catalogs)"
                            onConfigChanged()
                        } else {
                            statusMsg = "URL must start with https:// or stremio://"
                            isError = true
                        }
                    }
                    "move_addon_up" -> {
                        val url = session.parameters["url"]?.firstOrNull().orEmpty()
                        if (TankStorage.moveAddon(context, url, -1)) {
                            statusMsg = "Moved addon up"
                            onConfigChanged()
                        }
                    }
                    "move_addon_down" -> {
                        val url = session.parameters["url"]?.firstOrNull().orEmpty()
                        if (TankStorage.moveAddon(context, url, +1)) {
                            statusMsg = "Moved addon down"
                            onConfigChanged()
                        }
                    }
                    "remove_addon" -> {
                        val url = session.parameters["url"]?.firstOrNull().orEmpty()
                        TankStorage.removeAddon(context, url)
                        statusMsg = "Removed addon"
                        onConfigChanged()
                    }
                    "save_m3u" -> {
                        val url = session.parameters["m3u_url"]?.firstOrNull().orEmpty()
                        TankStorage.setM3uUrl(context, url)
                        LiveTvEngine.clearCache()
                        statusMsg = if (url.isBlank()) "Cleared Live TV M3U playlist" else "Saved Live TV M3U playlist"
                        onConfigChanged()
                    }
                    "save_epg" -> {
                        val url = session.parameters["epg_url"]?.firstOrNull().orEmpty()
                        TankStorage.setEpgUrl(context, url)
                        LiveTvEngine.clearCache()
                        statusMsg = if (url.isBlank()) "Cleared XMLTV EPG URL" else "Saved XMLTV EPG URL (Now & Next active)"
                        onConfigChanged()
                    }
                    "use_xtream_epg" -> {
                        val xt = TankStorage.getXtreamConfig(context)
                        if (xt != null && xt.isValid) {
                            val u = URLEncoder.encode(xt.username.trim(), "UTF-8")
                            val p = URLEncoder.encode(xt.password.trim(), "UTF-8")
                            TankStorage.setEpgUrl(context, "${xt.normalizedBase}/xmltv.php?username=$u&password=$p")
                            LiveTvEngine.clearCache()
                            statusMsg = "Configured Xtream XMLTV EPG URL"
                            onConfigChanged()
                        }
                    }
                    "save_xtream" -> {
                        val server = session.parameters["xt_server"]?.firstOrNull().orEmpty().trim()
                        val user = session.parameters["xt_user"]?.firstOrNull().orEmpty().trim()
                        val pass = session.parameters["xt_pass"]?.firstOrNull().orEmpty().trim()
                        if (server.isBlank() && user.isBlank() && pass.isBlank()) {
                            TankStorage.setXtreamConfig(context, null)
                            LiveTvEngine.clearCache()
                            statusMsg = "Cleared Xtream Codes login"
                            onConfigChanged()
                        } else {
                            val cfg = XtreamConfig(server, user, pass)
                            if (cfg.isValid) {
                                TankStorage.setXtreamConfig(context, cfg)
                                LiveTvEngine.clearCache()
                                statusMsg = "Saved Xtream Codes IPTV login"
                                onConfigChanged()
                            } else {
                                statusMsg = "Xtream Server must start with http:// or https:// and include username & password"
                                isError = true
                            }
                        }
                    }
                    "save_yt_oauth" -> {
                        val cid = session.parameters["yt_client_id"]?.firstOrNull().orEmpty().trim()
                        val csec = session.parameters["yt_client_secret"]?.firstOrNull().orEmpty().trim()
                        if (cid.isBlank() && csec.isBlank()) {
                            TankStorage.setYouTubeOAuthCreds(context, null)
                            TankStorage.saveYouTubeAuthSession(context, null)
                            statusMsg = "Cleared custom OAuth override & signed out"
                            onConfigChanged()
                        } else if (cid.isNotBlank() && csec.isNotBlank()) {
                            TankStorage.setYouTubeOAuthCreds(context, YouTubeOAuthCreds(cid, csec))
                            statusMsg = "Saved custom Google TV OAuth credentials"
                            onConfigChanged()
                        } else {
                            statusMsg = "Enter both Google TV OAuth Client ID and Client Secret"
                            isError = true
                        }
                    }
                    "yt_logout" -> {
                        TankStorage.saveYouTubeAuthSession(context, null)
                        statusMsg = "Signed out of YouTube"
                        onConfigChanged()
                    }
                    "create_live_group" -> {
                        val name = session.parameters["group_name"]?.firstOrNull().orEmpty().trim()
                        if (name.isBlank()) {
                            statusMsg = "Enter a name for the custom group"
                            isError = true
                        } else if (TankStorage.createCustomLiveGroup(context, name)) {
                            statusMsg = "Created Live TV custom group: $name (press ☰ / hold OK on any channel on TV to add it)"
                            onConfigChanged()
                        } else {
                            statusMsg = "Custom group \"$name\" already exists"
                            isError = true
                        }
                    }
                    "delete_live_group" -> {
                        val name = session.parameters["group_name"]?.firstOrNull().orEmpty().trim()
                        if (TankStorage.deleteCustomLiveGroup(context, name)) {
                            statusMsg = "Deleted custom group: $name"
                            onConfigChanged()
                        }
                    }
                    "upload_font" -> {
                        val tmpPath = files["font_file"]
                        val origName = session.parameters["font_file"]?.firstOrNull().orEmpty()
                        val safeName = File(origName).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                        if (tmpPath.isNullOrBlank() || (!safeName.endsWith(".ttf", true) && !safeName.endsWith(".otf", true))) {
                            statusMsg = "Please choose a valid .ttf or .otf font file"
                            isError = true
                        } else {
                            val srcFile = File(tmpPath)
                            if (srcFile.length() > 5L * 1024L * 1024L) {
                                statusMsg = "Font file must be under 5 MB"
                                isError = true
                            } else {
                                val dest = File(TankStorage.getFontsDir(context), safeName)
                                srcFile.copyTo(dest, overwrite = true)
                                TankStorage.updateSettings(context) { it.copy(customSubtitleFont = safeName) }
                                statusMsg = "Uploaded & activated subtitle font: $safeName"
                                onConfigChanged()
                            }
                        }
                    }
                    "select_font" -> {
                        val fname = session.parameters["font_name"]?.firstOrNull().orEmpty()
                        TankStorage.updateSettings(context) { it.copy(customSubtitleFont = fname) }
                        statusMsg = if (fname.isBlank()) "Switched to System Default font" else "Active subtitle font: $fname"
                        onConfigChanged()
                    }
                    "delete_font" -> {
                        val fname = session.parameters["font_name"]?.firstOrNull().orEmpty()
                        TankStorage.deleteCustomFont(context, fname)
                        statusMsg = "Deleted font: $fname"
                        onConfigChanged()
                    }
                    "set_audio_lang" -> {
                        val lang = session.parameters["lang"]?.firstOrNull() ?: "en"
                        val animeLang = session.parameters["anime_lang"]?.firstOrNull() ?: "ja"
                        TankStorage.updateSettings(context) {
                            it.copy(preferredAudioLang = lang, preferredAnimeAudioLang = animeLang)
                        }
                        statusMsg = "Audio & Anime language preferences updated"
                        onConfigChanged()
                    }
                    "save_collection_keys" -> {
                        val tmdb = session.parameters["tmdb_key"]?.firstOrNull().orEmpty().trim()
                        val trakt = session.parameters["trakt_client_id"]?.firstOrNull().orEmpty().trim()
                        TankStorage.setTmdbApiKey(context, tmdb)
                        TankStorage.setTraktClientId(context, trakt)
                        statusMsg = "Saved Collections API keys (TMDB${if (trakt.isNotBlank()) " & Trakt" else ""})"
                        onConfigChanged()
                    }
                }
            }.onFailure {
                statusMsg = "Error: ${it.message}"
                isError = true
            }
        }

        val account = TankStorage.getAccountSession(context)
        val addons = TankStorage.getAddons(context)
        val collections = TankStorage.getCollections(context)
        val tmdbApiKey = TankStorage.getTmdbApiKey(context)
        val traktClientId = TankStorage.getTraktClientId(context)
        val m3uUrl = TankStorage.getM3uUrl(context)
        val epgUrl = TankStorage.getEpgUrl(context)
        val xtream = TankStorage.getXtreamConfig(context)
        val ytCreds = TankStorage.getYouTubeOAuthCreds(context)
        val ytSession = TankStorage.getYouTubeAuthSession(context)
        val detectedEpg = LiveTvEngine.detectedM3uEpgUrls.firstOrNull().orEmpty()
        val settings = TankStorage.getSettings(context)
        val customFonts = TankStorage.listCustomFonts(context)
        val customLiveGroups = TankStorage.getCustomLiveGroups(context)
        val customGroupRows = customLiveGroups.joinToString("") { grp ->
            """
            <div class="card">
              <div class="card-info">
                <div class="addon-title">📁 ${escapeHtml(grp.name)}</div>
                <div class="addon-tags">${grp.channelKeys.size} channel(s)</div>
              </div>
              <div class="card-action">
                <form method="post" style="margin:0"><input type="hidden" name="action" value="delete_live_group"/><input type="hidden" name="group_name" value="${escapeHtml(grp.name)}"/><button class="danger small" type="submit">Delete</button></form>
              </div>
            </div>
            """.trimIndent()
        }

        val accountHtml = if (account == null) {
            """
            <form method="post">
              <input type="hidden" name="action" value="nuvio_login"/>
              <input type="email" name="email" placeholder="Nuvio account email" required style="margin-bottom:8px"/>
              <input type="password" name="password" placeholder="Password" required/>
              <div style="margin-top:10px"><button type="submit">Sign In & Sync Addons / Library</button></div>
            </form>
            """.trimIndent()
        } else {
            val profileButtons = account.profiles.joinToString("") { p ->
                val active = p.profileIndex == account.activeProfileIndex
                """
                <form method="post" style="display:inline-block;margin:0 6px 6px 0">
                  <input type="hidden" name="action" value="nuvio_profile"/>
                  <input type="hidden" name="profile_idx" value="${p.profileIndex}"/>
                  <button class="${if (active) "" else "secondary"}" type="submit">${if (active) "✓ " else ""}${escapeHtml(p.name)}</button>
                </form>
                """.trimIndent()
            }
            """
            <div class="card">
              <div class="card-info">
                <div class="addon-title">Signed in: ${escapeHtml(account.email)}</div>
                <div class="addon-tags">Profiles</div>
                <div style="margin-top:6px">$profileButtons</div>
              </div>
              <div class="card-action col-btns">
                <form method="post" style="margin:0"><input type="hidden" name="action" value="nuvio_sync"/><button type="submit">Sync Now</button></form>
                <form method="post" style="margin:0"><input type="hidden" name="action" value="nuvio_logout"/><button class="danger" type="submit">Sign Out</button></form>
              </div>
            </div>
            """.trimIndent()
        }

        val addonRows = addons.mapIndexed { idx, addon ->
            val tags = buildList {
                if (addon.hasStreams) add("Streams")
                if (addon.hasSubtitles) add("Subtitles")
                if (addon.catalogs.isNotEmpty()) add("${addon.catalogs.size} Catalogs")
            }.joinToString(" • ").ifBlank { "Catalog / Meta" }

            val upBtn = if (idx > 0) {
                """<form method="post" style="margin:0"><input type="hidden" name="action" value="move_addon_up"/><input type="hidden" name="url" value="${escapeHtml(addon.manifestUrl)}"/><button class="secondary small" type="submit">↑</button></form>"""
            } else ""
            val downBtn = if (idx < addons.lastIndex) {
                """<form method="post" style="margin:0"><input type="hidden" name="action" value="move_addon_down"/><input type="hidden" name="url" value="${escapeHtml(addon.manifestUrl)}"/><button class="secondary small" type="submit">↓</button></form>"""
            } else ""
            val removeBtn = if (addon.manifestUrl != TankStorage.DEFAULT_CINEMETA) {
                """<form method="post" style="margin:0"><input type="hidden" name="action" value="remove_addon"/><input type="hidden" name="url" value="${escapeHtml(addon.manifestUrl)}"/><button class="danger small" type="submit">Remove</button></form>"""
            } else ""

            """
            <div class="card">
              <div class="card-info">
                <div class="addon-title">${escapeHtml(addon.name)}</div>
                <div class="addon-tags">${escapeHtml(tags)}</div>
                <div class="addon-url">${escapeHtml(addon.manifestUrl)}</div>
              </div>
              <div class="card-action row-btns">$upBtn$downBtn$removeBtn</div>
            </div>
            """.trimIndent()
        }.joinToString("")

        val fontRows = buildString {
            val sysActive = settings.customSubtitleFont.isBlank()
            append(
                """
                <div class="card">
                  <div class="card-info"><div class="addon-title">System Default Font</div></div>
                  <div class="card-action">
                    <form method="post" style="margin:0"><input type="hidden" name="action" value="select_font"/><input type="hidden" name="font_name" value=""/><button class="${if (sysActive) "" else "secondary"} small" type="submit">${if (sysActive) "✓ Active" else "Use"}</button></form>
                  </div>
                </div>
                """.trimIndent()
            )
            customFonts.forEach { f ->
                val act = settings.customSubtitleFont == f
                append(
                    """
                    <div class="card">
                      <div class="card-info"><div class="addon-title">${escapeHtml(f)}</div></div>
                      <div class="card-action row-btns">
                        <form method="post" style="margin:0"><input type="hidden" name="action" value="select_font"/><input type="hidden" name="font_name" value="${escapeHtml(f)}"/><button class="${if (act) "" else "secondary"} small" type="submit">${if (act) "✓ Active" else "Use"}</button></form>
                        <form method="post" style="margin:0"><input type="hidden" name="action" value="delete_font"/><input type="hidden" name="font_name" value="${escapeHtml(f)}"/><button class="danger small" type="submit">Del</button></form>
                      </div>
                    </div>
                    """.trimIndent()
                )
            }
        }

        val langOptions = listOf(
            "en" to "English",
            "ja" to "Japanese",
            "es" to "Spanish",
            "fr" to "French",
            "hi" to "Hindi",
            "de" to "German",
            "auto" to "Stream Default"
        ).joinToString("") { (code, label) ->
            val sel = if (settings.preferredAudioLang == code) "selected" else ""
            "<option value=\"$code\" $sel>$label</option>"
        }

        val animeLangOptions = AnimeAudioMode.entries.joinToString("") { mode ->
            val sel = if (settings.preferredAnimeAudioLang.equals(mode.key, true)) "selected" else ""
            "<option value=\"${mode.key}\" $sel>${mode.label}</option>"
        }

        val xtEpgBtn = if (xtream != null && xtream.isValid) {
            """<form method="post" style="display:inline-block;margin:8px 0 0 8px"><input type="hidden" name="action" value="use_xtream_epg"/><button class="secondary" type="submit">Auto-Fill Xtream EPG</button></form>"""
        } else ""

        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width,initial-scale=1"/>
              <title>Nuvio Tank Local Dashboard</title>
              <style>
                * { box-sizing: border-box; }
                body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; background: #0A0B11; color: #F4F6FA; max-width: 700px; margin: 16px auto; padding: 0 16px 48px; }
                .tabs { display: flex; gap: 8px; margin-bottom: 16px; }
                .tab { flex: 1; text-align: center; text-decoration: none; padding: 10px; border-radius: 8px; font-weight: 700; font-size: 14px; background: #171A27; color: #9DA5B8; border: 1px solid #262B3E; }
                .tab.active { background: #123A44; color: #00E5FF; border-color: #00E5FF; }
                h2 { color: #00E5FF; margin: 0 0 4px; }
                h3 { color: #CBD5E1; margin: 22px 0 10px; font-size: 15.5px; }
                .sub { color: #9DA5B8; font-size: 13px; margin-bottom: 14px; }
                input, select { width: 100%; padding: 11px; border-radius: 8px; border: 1px solid #2A3045; background: #171A27; color: #fff; font-size: 14.5px; }
                button, a.btn { display: inline-block; text-decoration: none; padding: 10px 15px; border: 0; border-radius: 8px; background: #00E5FF; color: #051318; font-weight: 700; cursor: pointer; font-size: 13.5px; white-space: nowrap; }
                button.secondary, a.btn.secondary { background: #23283B; color: #F4F6FA; border: 1px solid #353D58; }
                button.danger { background: #DC2626; color: #fff; }
                button.small { padding: 7px 10px; font-size: 12.5px; }
                .card { display: flex; justify-content: space-between; align-items: center; gap: 12px; background: #171A27; border: 1px solid #262B3E; padding: 13px; border-radius: 10px; margin-bottom: 10px; }
                .card-info { min-width: 0; flex: 1; }
                .card-action { flex-shrink: 0; }
                .col-btns { display: flex; flex-direction: column; gap: 6px; }
                .row-btns { display: flex; align-items: center; gap: 6px; }
                .addon-title { font-weight: 700; font-size: 15px; margin-bottom: 3px; }
                .addon-tags { font-size: 12px; color: #00E5FF; margin-bottom: 4px; }
                .addon-url { font-size: 11.5px; color: #9DA5B8; overflow-wrap: anywhere; word-break: break-word; }
                .msg { background: ${if (isError) "#451A1A" else "#123B2B"}; border: 1px solid ${if (isError) "#B91C1C" else "#1E6B4B"}; color: ${if (isError) "#FECACA" else "#A7F3D0"}; padding: 12px; border-radius: 8px; margin-bottom: 16px; font-size: 14px; }
                .grid2 { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; margin-top: 8px; }
                .status-note { font-size: 13px; margin-top: 8px; color: #9DA5B8; }
              </style>
            </head>
            <body>
              <div class="tabs">
                <a class="tab" href="/remote">📱 TV Remote</a>
                <a class="tab active" href="/">⚙ Setup & Addons</a>
              </div>
              <h2>Nuvio Tank Local Dashboard</h2>
              <div class="sub">v0.8.4 • LAN Remote, IPTV EPG, YouTube Sign-In, Kaptain Collections, Subtitle Fonts & File Backup</div>
              ${if (statusMsg.isNotBlank()) "<div class='msg'>${escapeHtml(statusMsg)}</div>" else ""}

              <h3>▶ Play on TV Now (Remote Cast)</h3>
              <form method="post" style="display:flex;gap:8px">
                <input type="hidden" name="action" value="remote_cast"/>
                <input type="text" name="cast_url" placeholder="Paste YouTube link or direct .mp4 / .mkv / .m3u8 URL" required/>
                <button type="submit">Play</button>
              </form>

              <h3>1. Nuvio Account Sync</h3>
              $accountHtml

              <h3>2. Live TV — Xtream Codes (Fast Live API)</h3>
              <form method="post">
                <input type="hidden" name="action" value="save_xtream"/>
                <input type="text" name="xt_server" value="${escapeHtml(xtream?.normalizedBase ?: "")}" placeholder="http://provider-host:port"/>
                <div class="grid2">
                  <input type="text" name="xt_user" value="${escapeHtml(xtream?.username ?: "")}" placeholder="Username"/>
                  <input type="password" name="xt_pass" value="${escapeHtml(xtream?.password ?: "")}" placeholder="Password"/>
                </div>
                <div style="margin-top:10px"><button type="submit">Save Xtream Login</button></div>
              </form>

              <h3>3. Live TV — M3U Playlist & XMLTV EPG ("Now & Next")</h3>
              <form method="post" style="margin-bottom:10px">
                <input type="hidden" name="action" value="save_m3u"/>
                <input type="text" name="m3u_url" value="${escapeHtml(m3uUrl)}" placeholder="M3U URL: https://.../playlist.m3u8"/>
                <div style="margin-top:8px"><button type="submit">Save M3U Playlist</button></div>
              </form>
              ${if (epgUrl.isBlank() && detectedEpg.isNotBlank()) "<div class='addon-tags' style='margin-bottom:6px'>Auto-detected from M3U header: ${escapeHtml(detectedEpg)}</div>" else ""}
              <form method="post" style="display:inline-block;width:100%">
                <input type="hidden" name="action" value="save_epg"/>
                <input type="text" name="epg_url" value="${escapeHtml(epgUrl)}" placeholder="XMLTV EPG URL: .xml.gz (recommended), .xml, or .zip"/>
                <div class="status-note" style="margin-top:4px">Tip: Prefer your provider's <code>.xml.gz</code> link (e.g. m3u4u) — ~10× smaller & faster on Fire TV Stick. Plain <code>.xml</code> and <code>.zip</code> are also supported.</div>
                <div style="margin-top:8px"><button type="submit">Save XMLTV EPG</button></div>
              </form>
              $xtEpgBtn

              <h3>3b. YouTube Account (Home, Subscriptions & Watch Later)</h3>
              <div class="card" style="flex-direction:column;align-items:stretch">
                <div style="display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap">
                  <div>
                    <div class="addon-title">Status: <span style="color:#00E5FF">${if (ytSession != null) "✓ Signed In" else if (ytCreds != null) "Ready to Sign In" else "OAuth Keys Required"}</span></div>
                    <div class="status-note" style="margin-top:2px">Link your YouTube account directly from this phone browser (no TV typing needed).</div>
                  </div>
                  <div class="row-btns">
                    ${if (ytCreds != null) """<button type="button" onclick="startYtLogin()">${if (ytSession != null) "Re-Link YouTube" else "Sign In to YouTube Now"}</button>""" else ""}
                    ${if (ytSession != null) """<form method="post" style="margin:0"><input type="hidden" name="action" value="yt_logout"/><button class="danger small" type="submit">Sign Out</button></form>""" else ""}
                  </div>
                </div>
                <div id="ytAuthBox" style="display:none;margin-top:10px;padding-top:10px;border-top:1px solid #262B3E">
                  <div class="addon-tags">Device Code (auto-filled when you tap the link below):</div>
                  <div id="ytAuthCode" style="font-family:monospace;font-size:22px;font-weight:700;letter-spacing:2px;margin:4px 0 8px;color:#fff"></div>
                  <a id="ytAuthLink" class="btn" href="#" target="_blank" rel="noopener">Open Google Sign-In (Auto-Fill Code) ↗</a>
                  <div id="ytAuthStatus" class="status-note"></div>
                </div>
              </div>
              <details style="margin:6px 0 12px;color:#9DA5B8;font-size:13px">
                <summary style="cursor:pointer;padding:6px 0">Advanced: Custom Google TV OAuth Keys (Optional — built-in keys already active)</summary>
                <form method="post" style="margin-top:8px">
                  <input type="hidden" name="action" value="save_yt_oauth"/>
                  <input type="text" name="yt_client_id" value="" placeholder="Optional override: Google TV OAuth Client ID" style="margin-bottom:8px"/>
                  <input type="password" name="yt_client_secret" value="" placeholder="Optional override: Google TV OAuth Client Secret"/>
                  <div style="margin-top:8px"><button class="secondary small" type="submit">Save Custom OAuth Keys</button></div>
                </form>
              </details>

              <h3>3c. Live TV Custom Groups (${customLiveGroups.size})</h3>
              <div class="sub" style="margin-bottom:8px">Create custom channel groups here with your phone keyboard, then press ☰ Menu / hold OK on any channel on TV to add it.</div>
              <form method="post" style="display:flex;gap:8px;margin-bottom:10px">
                <input type="hidden" name="action" value="create_live_group"/>
                <input type="text" name="group_name" placeholder="New group name (e.g. UK Sports, Movies)" required/>
                <button type="submit">Create</button>
              </form>
              $customGroupRows

              <h3>4. Custom Subtitle Fonts (.ttf / .otf — e.g. Lexend Deca)</h3>
              <form method="post" enctype="multipart/form-data" style="display:flex;gap:8px;margin-bottom:10px">
                <input type="hidden" name="action" value="upload_font"/>
                <input type="file" name="font_file" accept=".ttf,.otf" required/>
                <button type="submit">Upload</button>
              </form>
              $fontRows

              <h3>5. Audio Languages (Movies/TV & Separate Anime Preference)</h3>
              <form method="post">
                <input type="hidden" name="action" value="set_audio_lang"/>
                <div class="grid2" style="margin-bottom:8px">
                  <div>
                    <div class="addon-tags">Movies & TV Shows</div>
                    <select name="lang">$langOptions</select>
                  </div>
                  <div>
                    <div class="addon-tags">Anime (Movies & Series)</div>
                    <select name="anime_lang">$animeLangOptions</select>
                  </div>
                </div>
                <button type="submit">Save Audio Preferences</button>
              </form>

              <h3>6. Install Addon Manually</h3>
              <form method="post">
                <input type="hidden" name="action" value="add_addon"/>
                <input type="text" name="url" placeholder="https://.../manifest.json or stremio://..." required/>
                <div style="margin-top:10px"><button type="submit">Install Addon</button></div>
              </form>

              <h3>Installed Addons (${addons.size})</h3>
              $addonRows

              <h3>7. Nuvio / Kaptain Collections Import (${collections.size} loaded)</h3>
              <div class="sub" style="margin-bottom:8px">Import a collections JSON or full <code>kaptain-profile-backup</code> .json exported from Desktop Nuvio / Kaptain.stream.</div>
              <div style="display:flex;gap:8px;align-items:center;margin-bottom:10px">
                <input type="file" id="collectionsFile" accept=".json,application/json"/>
                <button type="button" class="secondary" onclick="uploadCollections()">Import File</button>
              </div>
              <div id="collectionsStatus" class="status-note" style="margin-bottom:10px"></div>
              <form method="post" style="background:#171A27;border:1px solid #262B3E;padding:12px;border-radius:10px">
                <input type="hidden" name="action" value="save_collection_keys"/>
                <div class="addon-tags" style="margin-bottom:6px">TMDB API Key (v3 Key or v4 Read Token — required for TMDB Discover/Collection folders) • Status: <strong>${if (tmdbApiKey.isNotBlank()) "Saved" else "Not set"}</strong></div>
                <input type="password" name="tmdb_key" value="${escapeHtml(tmdbApiKey)}" placeholder="TMDB API Key or Bearer Read Access Token" style="margin-bottom:8px"/>
                <div class="addon-tags" style="margin-bottom:6px">Optional Trakt Client ID (for Trakt-backed folders like Awards) • Status: <strong>${if (traktClientId.isNotBlank()) "Saved" else "Not set"}</strong></div>
                <input type="password" name="trakt_client_id" value="${escapeHtml(traktClientId)}" placeholder="Optional Trakt Client ID" style="margin-bottom:10px"/>
                <button type="submit" class="secondary">Save Collections API Keys</button>
              </form>

              <h3>8. Backup & File Restore (Optional AES-GCM PIN Encryption)</h3>
              <form method="get" action="/backup.json" style="display:flex;gap:8px;margin-bottom:12px">
                <input type="password" name="pin" placeholder="Optional PIN to encrypt backup (leave blank for plain JSON)"/>
                <button class="secondary" type="submit">Download Backup</button>
              </form>
              <div style="background:#171A27;border:1px solid #262B3E;padding:12px;border-radius:10px">
                <input type="password" id="restorePin" placeholder="PIN (only if backup is encrypted)" style="margin-bottom:8px"/>
                <input type="file" id="backupFile" accept=".json,application/json" style="margin-bottom:10px"/>
                <button type="button" onclick="uploadBackup()">Upload & Restore Backup File</button>
                <div id="restoreStatus" class="status-note"></div>
              </div>

              <script>
                let ytPollTimer = null;
                async function startYtLogin() {
                  if (ytPollTimer) clearTimeout(ytPollTimer);
                  const box = document.getElementById('ytAuthBox');
                  const codeEl = document.getElementById('ytAuthCode');
                  const linkEl = document.getElementById('ytAuthLink');
                  const stEl = document.getElementById('ytAuthStatus');
                  box.style.display = 'block';
                  codeEl.textContent = '...';
                  linkEl.style.display = 'none';
                  stEl.style.color = '#00E5FF';
                  stEl.textContent = 'Requesting Google TV device code...';
                  try {
                    const res = await fetch('/api/yt-auth-start', { method: 'POST' });
                    const data = await res.json();
                    if (!data.ok) {
                      stEl.style.color = '#FECACA';
                      stEl.textContent = data.error || 'Could not start YouTube sign-in.';
                      return;
                    }
                    codeEl.textContent = data.user_code;
                    linkEl.href = data.verification_url_complete || data.verification_url;
                    linkEl.style.display = 'inline-block';
                    stEl.style.color = '#9DA5B8';
                    stEl.textContent = 'Tap the button above to approve on Google, then return here...';
                    let intervalSec = Math.max(3, data.interval || 5);
                    const poll = async () => {
                      try {
                        const body = new URLSearchParams();
                        body.set('device_code', data.device_code);
                        body.set('interval', String(intervalSec));
                        const pr = await fetch('/api/yt-auth-poll', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
                        body: body.toString() });
                        const pd = await pr.json();
                        if (pd.status === 'approved') {
                          stEl.style.color = '#A7F3D0';
                          stEl.textContent = '✓ YouTube connected! Reloading dashboard...';
                          setTimeout(() => window.location.reload(), 900);
                          return;
                        }
                        if (pd.status === 'slow_down' && pd.interval) {
                          intervalSec = Math.max(5, pd.interval);
                        } else if (pd.status === 'failed') {
                          stEl.style.color = '#FECACA';
                          stEl.textContent = pd.error || 'YouTube sign-in failed.';
                          return;
                        }
                        ytPollTimer = setTimeout(poll, intervalSec * 1000);
                      } catch (e) {
                        stEl.style.color = '#FECACA';
                        stEl.textContent = 'Poll error: ' + e.message;
                      }
                    };
                    ytPollTimer = setTimeout(poll, intervalSec * 1000);
                  } catch (e) {
                    stEl.style.color = '#FECACA';
                    stEl.textContent = 'Error: ' + e.message;
                  }
                }

                async function uploadBackup() {
                  const fileInput = document.getElementById('backupFile');
                  const pinInput = document.getElementById('restorePin');
                  const status = document.getElementById('restoreStatus');
                  if (!fileInput.files || !fileInput.files.length) {
                    status.style.color = '#FECACA';
                    status.textContent = 'Select a nuvio-tank-backup.json file first.';
                    return;
                  }
                  status.style.color = '#00E5FF';
                  status.textContent = 'Uploading and restoring...';
                  try {
                    const form = new FormData();
                    form.append('file', fileInput.files[0]);
                    form.append('pin', pinInput.value.trim());
                    const res = await fetch('/api/restore', {
                      method: 'POST',
                      headers: { 'X-Backup-Pin': pinInput.value.trim() },
                      body: form
                    });
                    const msg = await res.text();
                    status.style.color = res.ok ? '#A7F3D0' : '#FECACA';
                    status.textContent = msg;
                    if (res.ok) setTimeout(() => window.location.reload(), 900);
                  } catch (e) {
                    status.style.color = '#FECACA';
                    status.textContent = 'Upload error: ' + e.message;
                  }
                }

                async function uploadCollections() {
                  const fileInput = document.getElementById('collectionsFile');
                  const status = document.getElementById('collectionsStatus');
                  if (!fileInput.files || !fileInput.files.length) {
                    status.style.color = '#FECACA';
                    status.textContent = 'Select a collections .json file first.';
                    return;
                  }
                  status.style.color = '#00E5FF';
                  status.textContent = 'Uploading and importing collections...';
                  try {
                    const form = new FormData();
                    form.append('file', fileInput.files[0]);
                    const res = await fetch('/api/import-collections', {
                      method: 'POST',
                      body: form
                    });
                    const msg = await res.text();
                    status.style.color = res.ok ? '#A7F3D0' : '#FECACA';
                    status.textContent = msg;
                    if (res.ok) setTimeout(() => window.location.reload(), 900);
                  } catch (e) {
                    status.style.color = '#FECACA';
                    status.textContent = 'Import error: ' + e.message;
                  }
                }
              </script>
            </body>
            </html>
        """.trimIndent()

        return newFixedLengthResponse(Response.Status.OK, "text/html", html)
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
