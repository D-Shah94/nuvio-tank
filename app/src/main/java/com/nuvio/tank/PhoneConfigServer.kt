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
                        if (url.startsWith("http")) {
                            val added = AddonStore.addAddon(context, url)
                            statusMsg = "Added: ${added.name}"
                            onConfigChanged()
                        } else {
                            statusMsg = "URL must start with http:// or https://"
                        }
                    }
                    "remove" -> {
                        val url = session.parameters["url"]?.firstOrNull().orEmpty()
                        AddonStore.removeAddon(context, url)
                        statusMsg = "Removed addon"
                        onConfigChanged()
                    }
                    "toggle_player" -> {
                        val next = !AddonStore.useExternalPlayer(context)
                        AddonStore.setExternalPlayer(context, next)
                        statusMsg = if (next) "Switched to External Player" else "Switched to Internal ExoPlayer"
                        onConfigChanged()
                    }
                }
            }.onFailure {
                statusMsg = "Error: ${it.message}"
            }
        }

        val addons = AddonStore.getAddons(context)
        val extMode = AddonStore.useExternalPlayer(context)
        val rows = addons.joinToString("") { addon ->
            """
            <div class="card">
                <div><strong>${escapeHtml(addon.name)}</strong><br><small>${escapeHtml(addon.manifestUrl)}</small></div>
                <form method="post" style="margin:0">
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
                body { font-family: sans-serif; background: #121218; color: #eee; max-width: 640px; margin: 24px auto; padding: 0 16px; }
                input[type=text] { width: 100%; padding: 12px; box-sizing: border-box; border-radius: 6px; border: 1px solid #333; background: #1e1e2a; color: #fff; }
                button { padding: 10px 16px; border: 0; border-radius: 6px; background: #00b8d4; color: #000; font-weight: bold; cursor: pointer; margin-top: 10px; }
                button.danger { background: #e53935; color: #fff; margin-top: 0; }
                .card { display: flex; justify-content: space-between; align-items: center; gap: 12px; background: #1b1b26; padding: 12px; border-radius: 8px; margin-bottom: 10px; word-break: break-all; }
                .msg { background: #1f3b2c; padding: 10px; border-radius: 6px; margin-bottom: 16px; }
              </style>
            </head>
            <body>
              <h2>Nuvio Tank — Fire OS 5 Setup</h2>
              ${if (statusMsg.isNotBlank()) "<div class='msg'>${escapeHtml(statusMsg)}</div>" else ""}
              <form method="post">
                <input type="hidden" name="action" value="add"/>
                <label>Paste Stremio / Nuvio Addon Manifest URL (AIOStreams, Torrentio, TorBox, etc.):</label><br/><br/>
                <input type="text" name="url" placeholder="https://.../manifest.json" required/>
                <button type="submit">Install Addon</button>
              </form>
              <hr style="border-color:#2a2a38;margin:24px 0"/>
              <form method="post">
                <input type="hidden" name="action" value="toggle_player"/>
                <p>Playback Mode: <strong>${if (extMode) "External Player (VLC / MX Player)" else "Internal Media3 ExoPlayer"}</strong></p>
                <button type="submit">Switch Playback Mode</button>
              </form>
              <hr style="border-color:#2a2a38;margin:24px 0"/>
              <h3>Installed Addons</h3>
              $rows
            </body>
            </html>
        """.trimIndent()

        return newFixedLengthResponse(Response.Status.OK, "text/html", html)
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}