package com.nuvio.tank

import android.content.Context
import fi.iki.elonen.NanoHTTPD

class PhoneConfigServer(
    private val context: Context,
    port: Int = 8765,
    private val onConfigChanged: () -> Unit
) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response {
        var statusMsg = ""
        var isError = false

        if (session.method == Method.POST) {
            runCatching {
                session.parseBody(HashMap())
                val action = session.parameters["action"]?.firstOrNull()
                when (action) {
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
                        statusMsg = if (url.isBlank()) "Cleared Live TV playlist" else "Saved Live TV M3U playlist"
                        onConfigChanged()
                    }
                    "set_audio_lang" -> {
                        val lang = session.parameters["lang"]?.firstOrNull() ?: "en"
                        TankStorage.updateSettings(context) { it.copy(preferredAudioLang = lang) }
                        statusMsg = "Preferred audio language updated"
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
        val m3uUrl = TankStorage.getM3uUrl(context)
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
              <div class="card-action" style="display:flex;flex-direction:column;gap:6px">
                <form method="post" style="margin:0"><input type="hidden" name="action" value="nuvio_sync"/><button type="submit">Sync Now</button></form>
                <form method="post" style="margin:0"><input type="hidden" name="action" value="nuvio_logout"/><button class="danger" type="submit">Sign Out</button></form>
              </div>
            </div>
            """.trimIndent()
        }

        val addonRows = addons.joinToString("") { addon ->
            val tags = buildList {
                if (addon.hasStreams) add("Streams")
                if (addon.hasSubtitles) add("Subtitles")
                if (addon.catalogs.isNotEmpty()) add("${addon.catalogs.size} Catalogs")
            }.joinToString(" • ").ifBlank { "Catalog / Meta" }

            """
            <div class="card">
              <div class="card-info">
                <div class="addon-title">${escapeHtml(addon.name)}</div>
                <div class="addon-tags">${escapeHtml(tags)}</div>
                <div class="addon-url">${escapeHtml(addon.manifestUrl)}</div>
              </div>
              <form method="post" class="card-action">
                <input type="hidden" name="action" value="remove_addon"/>
                <input type="hidden" name="url" value="${escapeHtml(addon.manifestUrl)}"/>
                <button class="danger" type="submit">Remove</button>
              </form>
            </div>
            """.trimIndent()
        }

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
                body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; background: #0B0C12; color: #F4F6FA; max-width: 680px; margin: 18px auto; padding: 0 16px 40px; }
                h2 { color: #00E5FF; margin-bottom: 4px; }
                h3 { color: #CBD5E1; margin: 22px 0 10px; }
                .sub { color: #9DA5B8; font-size: 13px; margin-bottom: 16px; }
                input, select { width: 100%; padding: 12px; border-radius: 8px; border: 1px solid #2A3045; background: #171A26; color: #fff; font-size: 15px; }
                button { padding: 10px 15px; border: 0; border-radius: 8px; background: #00E5FF; color: #051318; font-weight: 700; cursor: pointer; font-size: 13.5px; white-space: nowrap; }
                button.secondary { background: #23283B; color: #F4F6FA; border: 1px solid #353D58; }
                button.danger { background: #DC2626; color: #fff; }
                .card { display: flex; justify-content: space-between; align-items: center; gap: 14px; background: #171A26; border: 1px solid #25293A; padding: 14px; border-radius: 10px; margin-bottom: 10px; }
                .card-info { min-width: 0; flex: 1; }
                .card-action { flex-shrink: 0; margin: 0; }
                .addon-title { font-weight: 700; font-size: 15px; margin-bottom: 3px; }
                .addon-tags { font-size: 12px; color: #00E5FF; margin-bottom: 4px; }
                .addon-url { font-size: 12px; color: #9DA5B8; overflow-wrap: anywhere; word-break: break-word; }
                .msg { background: ${if (isError) "#451A1A" else "#123B2B"}; border: 1px solid ${if (isError) "#B91C1C" else "#1E6B4B"}; color: ${if (isError) "#FECACA" else "#A7F3D0"}; padding: 12px; border-radius: 8px; margin-bottom: 16px; font-size: 14px; }
              </style>
            </head>
            <body>
              <h2>Nuvio Tank Companion</h2>
              <div class="sub">Fire OS 5 • v0.3 Remote Setup & Cloud Sync</div>
              ${if (statusMsg.isNotBlank()) "<div class='msg'>${escapeHtml(statusMsg)}</div>" else ""}

              <h3>1. Nuvio Account Sync</h3>
              $accountHtml

              <h3>2. Live TV (IPTV M3U Playlist)</h3>
              <form method="post">
                <input type="hidden" name="action" value="save_m3u"/>
                <input type="text" name="m3u_url" value="${escapeHtml(m3uUrl)}" placeholder="https://.../playlist.m3u8"/>
                <div style="margin-top:10px"><button type="submit">Save M3U Playlist</button></div>
              </form>

              <h3>3. Preferred Audio Language</h3>
              <form method="post" style="display:flex;gap:10px">
                <input type="hidden" name="action" value="set_audio_lang"/>
                <select name="lang">$langOptions</select>
                <button type="submit">Save</button>
              </form>

              <h3>4. Install Addon Manually</h3>
              <form method="post">
                <input type="hidden" name="action" value="add_addon"/>
                <input type="text" name="url" placeholder="https://.../manifest.json or stremio://..." required/>
                <div style="margin-top:10px"><button type="submit">Install Addon</button></div>
              </form>

              <h3>Installed Addons (${addons.size})</h3>
              $addonRows
            </body>
            </html>
        """.trimIndent()

        return newFixedLengthResponse(Response.Status.OK, "text/html", html)
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
