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

        if (session.method == Method.POST) {
            runCatching {
                session.parseBody(HashMap())
                val action = session.parameters["action"]?.firstOrNull()
                when (action) {
                    "add" -> {
                        val url = session.parameters["url"]?.firstOrNull().orEmpty()
                        if (url.trim().startsWith("http", true) || url.trim().startsWith("stremio://", true)) {
                            val added = TankStorage.addAddon(context, url)
                            statusMsg = "Installed: ${added.name}"
                            onConfigChanged()
                        } else {
                            statusMsg = "URL must start with https:// or stremio://"
                        }
                    }
                    "remove" -> {
                        val url = session.parameters["url"]?.firstOrNull().orEmpty()
                        TankStorage.removeAddon(context, url)
                        statusMsg = "Removed addon"
                        onConfigChanged()
                    }
                    "toggle_player" -> {
                        val s = TankStorage.updateSettings(context) { it.copy(useExternalPlayer = !it.useExternalPlayer) }
                        statusMsg = if (s.useExternalPlayer) "Switched to External Player" else "Switched to Internal ExoPlayer"
                        onConfigChanged()
                    }
                    "toggle_hw_sort" -> {
                        val s = TankStorage.updateSettings(context) { it.copy(hardwareAwareSort = !it.hardwareAwareSort) }
                        statusMsg = "Hardware-aware sorting: ${if (s.hardwareAwareSort) "ON" else "OFF"}"
                        onConfigChanged()
                    }
                    "toggle_failover" -> {
                        val s = TankStorage.updateSettings(context) { it.copy(autoFailover = !it.autoFailover) }
                        statusMsg = "Auto-failover on decode error: ${if (s.autoFailover) "ON" else "OFF"}"
                        onConfigChanged()
                    }
                }
            }.onFailure {
                statusMsg = "Error: ${it.message}"
            }
        }

        val addons = TankStorage.getAddons(context)
        val settings = TankStorage.getSettings(context)

        val rows = addons.joinToString("") { addon ->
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
                    <input type="hidden" name="action" value="remove"/>
                    <input type="hidden" name="url" value="${escapeHtml(addon.manifestUrl)}"/>
                    <button class="danger" type="submit">Remove</button>
                </form>
            </div>
            """.trimIndent()
        }

        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width,initial-scale=1"/>
              <title>Nuvio Tank Setup</title>
              <style>
                * { box-sizing: border-box; }
                body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; background: #0B0C12; color: #F4F6FA; max-width: 680px; margin: 20px auto; padding: 0 16px 40px; }
                h2 { color: #00E5FF; margin-bottom: 6px; }
                h3 { color: #CBD5E1; margin-top: 24px; }
                .sub { color: #9DA5B8; font-size: 14px; margin-bottom: 18px; }
                input[type=text] { width: 100%; padding: 13px; border-radius: 8px; border: 1px solid #2A3045; background: #171A26; color: #fff; font-size: 15px; }
                button { padding: 10px 16px; border: 0; border-radius: 8px; background: #00E5FF; color: #051318; font-weight: 700; cursor: pointer; font-size: 14px; white-space: nowrap; }
                button.secondary { background: #23283B; color: #F4F6FA; border: 1px solid #353D58; }
                button.danger { background: #DC2626; color: #fff; padding: 9px 14px; }
                .card { display: flex; justify-content: space-between; align-items: center; gap: 14px; background: #171A26; border: 1px solid #25293A; padding: 14px; border-radius: 10px; margin-bottom: 10px; }
                .card-info { min-width: 0; flex: 1; }
                .card-action { flex-shrink: 0; margin: 0; }
                .addon-title { font-weight: 700; font-size: 15px; margin-bottom: 3px; }
                .addon-tags { font-size: 12px; color: #00E5FF; margin-bottom: 5px; }
                .addon-url { font-size: 12px; color: #9DA5B8; overflow-wrap: anywhere; word-break: break-word; }
                .msg { background: #123B2B; border: 1px solid #1E6B4B; color: #A7F3D0; padding: 12px; border-radius: 8px; margin-bottom: 16px; font-size: 14px; }
                .row { display: flex; justify-content: space-between; align-items: center; gap: 12px; background: #171A26; border: 1px solid #25293A; padding: 12px 14px; border-radius: 10px; margin-bottom: 8px; }
              </style>
            </head>
            <body>
              <h2>Nuvio Tank</h2>
              <div class="sub">Fire OS 5 Remote Companion • v0.2</div>
              ${if (statusMsg.isNotBlank()) "<div class='msg'>${escapeHtml(statusMsg)}</div>" else ""}
              <form method="post">
                <input type="hidden" name="action" value="add"/>
                <input type="text" name="url" placeholder="Paste https://.../manifest.json or stremio://..." required/>
                <div style="margin-top:10px"><button type="submit">Install Addon</button></div>
              </form>

              <h3>Quick Settings</h3>
              <div class="row">
                <div><strong>Playback Engine</strong><br><small style="color:#9DA5B8">${if (settings.useExternalPlayer) "External Player (VLC / MX)" else "Internal Media3 ExoPlayer"}</small></div>
                <form method="post" style="margin:0"><input type="hidden" name="action" value="toggle_player"/><button class="secondary" type="submit">Switch</button></form>
              </div>
              <div class="row">
                <div><strong>Hardware-Aware Stream Sort</strong><br><small style="color:#9DA5B8">Ranks 1080p/720p H.264 above 4K/10-bit HEVC</small></div>
                <form method="post" style="margin:0"><input type="hidden" name="action" value="toggle_hw_sort"/><button class="secondary" type="submit">${if (settings.hardwareAwareSort) "ON" else "OFF"}</button></form>
              </div>
              <div class="row">
                <div><strong>Auto-Failover</strong><br><small style="color:#9DA5B8">Tries next stream automatically on decode error</small></div>
                <form method="post" style="margin:0"><input type="hidden" name="action" value="toggle_failover"/><button class="secondary" type="submit">${if (settings.autoFailover) "ON" else "OFF"}</button></form>
              </div>

              <h3>Installed Addons (${addons.size})</h3>
              $rows
            </body>
            </html>
        """.trimIndent()

        return newFixedLengthResponse(Response.Status.OK, "text/html", html)
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
