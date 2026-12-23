// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.remote

import android.os.Build
import android.os.SystemClock
import com.ferlagod.mis2fa.data.local.SecureSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/**
 * Inicio de sesión de Nextcloud en el navegador ("Login Flow v2"), como en Mis Notas.
 *
 * 1. [start] pide al servidor una sesión y devuelve la dirección que hay que abrir en el
 *    navegador. Allí el usuario entra con su cuenta (también con 2FA o SSO) y autoriza la app.
 * 2. [poll] pregunta cada pocos segundos hasta que el servidor entrega una contraseña de
 *    aplicación nueva, exclusiva de este dispositivo y revocable desde Nextcloud.
 *
 * La app nunca ve la contraseña de la cuenta. Todo el proceso exige HTTPS (ver [secureUrl]).
 * Referencia: https://docs.nextcloud.com/server/latest/developer_manual/client_apis/LoginFlow/
 */
class LoginFlow(private val http: OkHttpClient = WebDavClient.sharedHttpClient) {

    class Session(val server: String, val loginUrl: String, val pollEndpoint: String, val token: String)

    class Result(val server: String, val loginName: String, val appPassword: String)

    /** El servidor no ofrece Login Flow v2 (no es Nextcloud, o es muy antiguo). */
    class NotSupportedException : Exception("Login Flow v2 no disponible")

    /** El servidor da una dirección sin cifrar por la que viajaría la contraseña. */
    class InsecureException : Exception("El servidor da una dirección sin HTTPS")

    /** El usuario no ha autorizado la app a tiempo. */
    class ExpiredException : Exception("El inicio de sesión ha caducado")

    /** @param serverUrl dirección ya normalizada con [SecureSettings.normalizeServerUrl]. */
    suspend fun start(serverUrl: String): Session = withContext(Dispatchers.IO) {
        val server = WebDavClient.resolveServerUrl(serverUrl.substringBefore("/remote.php"), http)
        val url = "$server/index.php/login/v2".toHttpUrlOrNull() ?: throw WebDavInvalidUrlException(server)
        val request = Request.Builder().url(url).post(FormBody.Builder().build()).header("User-Agent", DEVICE_NAME).build()
        http.newCall(request).execute().use { response ->
            if (response.isRedirect) throw WebDavRedirectException(response.code)
            if (response.code == 404 || response.code == 405) throw NotSupportedException()
            if (!response.isSuccessful) throw WebDavException(response.code, "Inicio de sesión fallido (${response.code})")
            try {
                val json = JSONObject(response.peekBody(MAX_BYTES).string())
                val poll = json.getJSONObject("poll")
                Session(
                    server = server,
                    loginUrl = secureUrl(json.getString("login"), server),
                    pollEndpoint = secureUrl(poll.getString("endpoint"), server),
                    token = poll.getString("token")
                )
            } catch (_: JSONException) {
                throw NotSupportedException()
            }
        }
    }

    /**
     * Espera a que el usuario autorice la app en el navegador. Se cancela con la corrutina. El
     * servidor invalida la sesión a los 20 minutos.
     */
    suspend fun poll(session: Session): Result {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            pollOnce(session)?.let { return it }
            delay(INTERVAL_MS)
        }
        throw ExpiredException()
    }

    private suspend fun pollOnce(session: Session): Result? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(session.pollEndpoint)
            .post(FormBody.Builder().add("token", session.token).build())
            .header("User-Agent", DEVICE_NAME)
            .build()
        val text = try {
            http.newCall(request).execute().use { response ->
                // 404 mientras el usuario no ha terminado.
                if (!response.isSuccessful) return@withContext null
                response.peekBody(MAX_BYTES).string()
            }
        } catch (_: IOException) {
            // Un corte momentáneo (p. ej. con la app en segundo plano) no cancela el inicio de sesión.
            return@withContext null
        }
        try {
            val json = JSONObject(text)
            Result(
                server = SecureSettings.normalizeServerUrl(secureUrl(json.getString("server"), session.server)) ?: session.server,
                loginName = json.getString("loginName"),
                appPassword = json.getString("appPassword")
            )
        } catch (_: JSONException) {
            throw NotSupportedException()
        }
    }

    companion object {
        private const val INTERVAL_MS = 2_000L
        private const val TIMEOUT_MS = 20 * 60_000L
        private const val MAX_BYTES = 64L * 1024

        /** Nombre con el que aparece el dispositivo en Nextcloud → Seguridad → Dispositivos. */
        private val DEVICE_NAME: String
            get() = "Mis 2FA (${Build.MANUFACTURER} ${Build.MODEL})".replace(Regex("[^\\x20-\\x7E]"), "")

        /**
         * Dirección dada por el servidor, siempre con HTTPS. Detrás de un proxy mal configurado
         * Nextcloud cree que se usa HTTP y devuelve direcciones `http://`: si son del mismo
         * servidor se corrigen; si son de otro, se rechazan.
         */
        internal fun secureUrl(raw: String, server: String): String {
            val url = raw.toHttpUrlOrNull() ?: throw NotSupportedException()
            if (url.isHttps) return raw
            val base = server.toHttpUrlOrNull() ?: throw NotSupportedException()
            if (!base.isHttps || !url.host.equals(base.host, ignoreCase = true)) throw InsecureException()
            return url.newBuilder().scheme("https").port(base.port).build().toString()
        }
    }
}
