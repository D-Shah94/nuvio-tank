package com.nuvio.tank

import android.content.Context
import fi.iki.elonen.NanoHTTPD

class PhoneConfigServer(
    private val context: Context,
    port: Int = 8765,
    private val onConfigChanged: () -> Unit,
    private val onRemoteCast: (String) -> Unit = {}
) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response {
        // Direct JSON backup file download
        if (session.method == Method.GET && session.uri == "/backup.json") {
            val json = TankStorage.exportBackupJson(context)
            return newFixedLengthResponse(Response.Status.OK, "application/json", json).apply {
                addHeader("Content-Disposition", "attachment; filename=\"nuvio-tank-backup.json\"")
            }
        }

        var statusMsg = ""
        var isError = false

        if (session.method == Method.POST) {
            runCatching {
                session.parseBody(HashMap())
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
                            statusMsg = "Installed addon: ${added.name}"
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
                    "set_audio_lang" -> {
                        val lang = session.parameters["lang"]?.firstOrNull() ?: "en"
                        TankStorage.updateSettings(context) { it.copy(preferredAudioLang = lang) }
                        statusMsg = "Preferred audio language updated"
                        onConfigChanged()
                    }
                    "import_backup" -> {
                        val rawJson = session.parameters["backup_json"]?.firstOrNull().orEmpty()
                        val (ok, msg) = TankStorage.importBackupJson(context, rawJson)
                        statusMsg = msg
                        isError = !ok
                        if (ok) onConfigChanged()
                    }
                }
            }.onFailure {
                statusMsg = "Error: ${it.message}"
                isError = true
            }
        }

        val account = TankStorage.getAccountSession(context)
        val addons = TankStorage.getAddons(context)
        val m3uUrl = TankStorage.getM3uUrl(context)
        val xtream = TankStorage.getXtreamConfig(context)
        val settings = TankStorage.getSettings(context)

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

        val langOptions = listOf(
            "en" to "English",
            "ja" to "Japanese (Anime)",
            "es" to "Spanish",
            "fr" to "French",
            "hi" to "Hindi",
            "de" to "German",
            "auto" to "Stream Default"
        ).joinToString("") { (code, label) ->
            val sel = if (settings.preferredAudioLang == code) "selected" else ""
            "<option value=\"$code\" $sel>$label</option>"
        }

        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width,initial-scale=1"/>
              <title>Nuvio Tank Companion</title>
              <style>
                * { box-sizing: border-box; }
                body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; background: #0A0B11; color: #F4F6FA; max-width: 700px; margin: 18px auto; padding: 0 16px 48px; }
                h2 { color: #00E5FF; margin-bottom: 4px; }
                h3 { color: #CBD5E1; margin: 24px 0 10px; font-size: 16px; }
                .sub { color: #9DA5B8; font-size: 13px; margin-bottom: 16px; }
                input, select, textarea { width: 100%; padding: 11px; border-radius: 8px; border: 1px solid #2A3045; background: #171A27; color: #fff; font-size: 14.5px; }
                textarea { min-height: 90px; font-family: monospace; font-size: 12px; }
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
              </style>
            </head>
            <body>
              <h2>Nuvio Tank Companion</h2>
              <div class="sub">Fire OS 5 • v0.5 Remote Cast, Cloud Sync, IPTV & Backup</div>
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

              <h3>3. Live TV — M3U Playlist URL</h3>
              <form method="post">
                <input type="hidden" name="action" value="save_m3u"/>
                <input type="text" name="m3u_url" value="${escapeHtml(m3uUrl)}" placeholder="https://.../playlist.m3u8"/>
                <div style="margin-top:10px"><button type="submit">Save M3U Playlist</button></div>
              </form>

              <h3>4. Preferred Audio Language</h3>
              <form method="post" style="display:flex;gap:10px">
                <input type="hidden" name="action" value="set_audio_lang"/>
                <select name="lang">$langOptions</select>
                <button type="submit">Save</button>
              </form>

              <h3>5. Install Addon Manually</h3>
              <form method="post">
                <input type="hidden" name="action" value="add_addon"/>
                <input type="text" name="url" placeholder="https://.../manifest.json or stremio://..." required/>
                <div style="margin-top:10px"><button type="submit">Install Addon</button></div>
              </form>

              <h3>Installed Addons (${addons.size})</h3>
              $addonRows

              <h3>6. Backup & Restore Settings</h3>
              <div style="margin-bottom:10px">
                <a class="btn secondary" href="/backup.json" download="nuvio-tank-backup.json">Download Backup JSON</a>
              </div>
              <form method="post">
                <input type="hidden" name="action" value="import_backup"/>
                <textarea name="backup_json" placeholder="Paste previously exported nuvio-tank-backup.json here to restore..."></textarea>
                <div style="margin-top:8px"><button class="secondary" type="submit">Restore Backup JSON</button></div>
              </form>
            </body>
            </html>
        """.trimIndent()

        return newFixedLengthResponse(Response.Status.OK, "text/html", html)
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
