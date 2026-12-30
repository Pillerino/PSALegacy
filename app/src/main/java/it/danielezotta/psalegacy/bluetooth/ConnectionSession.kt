package it.danielezotta.psalegacy.bluetooth

import android.bluetooth.BluetoothSocket
import android.content.Context
import it.danielezotta.psalegacy.AppState.LogTag
import it.danielezotta.psalegacy.protocol.ClearMessage
import it.danielezotta.psalegacy.protocol.FrameCodec
import it.danielezotta.psalegacy.protocol.MessageCodec
import it.danielezotta.psalegacy.protocol.ProtocolConstants
import it.danielezotta.psalegacy.protocol.ProtocolException
import it.danielezotta.psalegacy.protocol.SessionMachine
import it.danielezotta.psalegacy.util.toHexString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads frames from the socket, feeds them to the [SessionMachine], and writes
 * back any responses. Runs on its own thread (see [run]).
 *
 * Logs every operation: raw wire frames (hex), decrypted clear messages (hex),
 * parsed message summaries and everything transmitted back.
 */
class ConnectionSession(
    private val socket: BluetoothSocket,
    private val machine: SessionMachine,
    // File di testo privato dell'app, MAI nel repo: una riga con il JSON del
    // token CEA copiato dal campo "token" dentro il SET CEA.Permission.List
    // osservato in un log di MyPeugeot (base64, non il JWT). Senza questo file
    // la sessione resta "anonima": SupportedVersions e UIN rispondono comunque,
    // VIN e SmartApps restano 403. Il token Peugeot scade dopo pochi giorni.
    private val ceaTokenFile: File? = null,
    private val logger: (LogTag, String) -> Unit = { _, _ -> }
) {
    private companion object {
        const val MAX_FRAME_LENGTH = 0x7FFF
        const val PRE_AUTH_GRACE_MS = 120_000L
        const val CEA_MAGIC: Byte = 0xA5.toByte()
        const val CEA_SRC_ID = "cea://com.psa.mym.mypeugeot@020000000000:0"
        const val CEA_READ_TIMEOUT_MS = 2500
        const val CEA_PROBE_TIMEOUT_MS = 8000
        const val CEA_KEEPALIVE_MS = 7000L
    }

    @Volatile
    private var closed = false

    @Volatile
    private var output: DataOutputStream? = null

    private val hadActivity = AtomicBoolean(false)

    private val writeLock = Any()

    fun run() {
        try {
            val input = socket.inputStream
            val output = DataOutputStream(socket.outputStream)
            this.output = output

            if (runCeaProbeAndDiscovery(input, output)) {
                return
            }

            val frameCodec = FrameCodec(machine.encryption)
            // The car sends its AuthRequest right after connecting. Devices that
            // never speak the protocol (earphones, random connections) would
            // otherwise hold this session open forever: cut them off once the
            // grace period elapses so the app returns to listening.
            val watchdog = PreAuthWatchdog(PRE_AUTH_GRACE_MS) {
                if (!closed && !hadActivity.get()) {
                    logger(
                        LogTag.ERR,
                        "Nessun dato di protocollo valido entro ${PRE_AUTH_GRACE_MS} ms; chiusura connessione"
                    )
                    close()
                }
            }
            watchdog.start()

            // Blocking read with no idle timeout, like the original app: the car
            // owns the connection lifecycle and may send data long after connecting
            // (e.g. the finished trip at engine stop).
            while (true) {
                val frame = readFrame(input) ?: break
                logger(LogTag.RX, "frame (${frame.size} B): ${frame.toHexString()}")
                val clearBytes = try {
                    frameCodec.decode(frame)
                } catch (e: ProtocolException) {
                    logger(LogTag.ERR, "Frame non valido ignorato: ${e.message}")
                    continue
                }
                hadActivity.set(true)
                watchdog.cancel()
                logger(LogTag.RX, "clear (${clearBytes.size} B): ${clearBytes.toHexString()}")

                val headerId: Short
                val headerSeq: Short
                if (clearBytes.size >= ProtocolConstants.CLEAR_HEADER_SIZE - 1) {
                    headerId = ((clearBytes[6].toInt() and 0xFF) shl 8 or (clearBytes[7].toInt() and 0xFF)).toShort()
                    headerSeq = ((clearBytes[8].toInt() and 0xFF) shl 8 or (clearBytes[9].toInt() and 0xFF)).toShort()
                } else {
                    headerId = -1
                    headerSeq = -1
                }
                val clear = try {
                    MessageCodec.decode(clearBytes)
                } catch (e: ProtocolException) {
                    logger(
                        LogTag.ERR,
                        "Messaggio non valido ignorato: ${e.message} " +
                            "(id=${ProtocolConstants.messageName(headerId)} raw=$headerId seq=$headerSeq)"
                    )
                    continue
                }
                logger(LogTag.RX, "msg ${ProtocolConstants.messageName(clear.messageId)} seq=${clear.sequence}")
                val response = machine.onClearMessage(clear)
                if (response != null) {
                    send(response)
                }
            }
        } catch (e: IOException) {
            logger(LogTag.INFO, "Connessione terminata: ${e.message}")
        } finally {
            closed = true
            try {
                socket.close()
            } catch (_: IOException) {
            }
            machine.connClosed()
        }
    }

    /**
     * Esegue il probe CEA 1.1.2 e, se l'infotainment risponde con un JSON valido,
     * invia query di scoperta successive registrando le risposte in chiaro.
     * Restituisce true se la sessione CEA è stata gestita (anche in caso di chiusura remota),
     * false per consentire il fallback sul loop legacy SMARTAPPS V1.
     */
    private fun runCeaProbeAndDiscovery(input: InputStream, out: DataOutputStream): Boolean {
        val mac = socket.remoteDevice.address.replace(":", "")
        val defaultDstId = "cea://PEUGEOT@$mac:0"
        val zeroSessionKey = "00000000-0000-0000-0000-000000000000"

        val probeJson = buildCeaGetQuery(
            dstId = defaultDstId,
            sessionKey = zeroSessionKey,
            keys = listOf("CEA.Protocol.SupportedVersions")
        )
        writeCeaFrame(out, probeJson, "probe")

        val firstReply = readNextCeaFrameWithGrace(input, CEA_PROBE_TIMEOUT_MS) ?: return false
        hadActivity.set(true)
        val firstObj = parseCeaReply(firstReply) ?: return false

        var activeDstId = firstObj.optString("srcid").takeIf { it.isNotBlank() } ?: defaultDstId
        var activeSessionKey = firstObj.optString("sessionKey").takeIf { it.isNotBlank() } ?: zeroSessionKey

        // Solo letture (GET) con chiavi osservate nel traffico di MyPeugeot: valide anche
        // senza sessione autenticata (chiave tutta a zero)
        val discoveryBatches = listOf(
            listOf("CEA.VehicleData.Configuration.UIN")
        )

        for ((index, keys) in discoveryBatches.withIndex()) {
            if (closed) break
            val reqJson = buildCeaGetQuery(
                dstId = activeDstId,
                sessionKey = activeSessionKey,
                keys = keys
            )
            writeCeaFrame(out, reqJson, "CEA discovery #${index + 1}")

            val replyBytes = readNextCeaFrameWithGrace(input, CEA_READ_TIMEOUT_MS) ?: break
            val replyObj = parseCeaReply(replyBytes)
            replyObj?.optString("srcid")?.takeIf { it.isNotBlank() }?.let { activeDstId = it }
        }

        // Apre una sessione autenticata, come fa MyPeugeot, solo se è stato fornito un
        // token CEA valido. Senza token l'app resta nella modalità "sola lettura pubblica"
        // di sopra (SupportedVersions/UIN) e VIN/SmartApps restano 403.
        val token = ceaTokenFile?.takeIf { it.canRead() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        if (token != null) {
            val openJson = buildCeaSetQuery(
                dstId = activeDstId,
                sessionKey = activeSessionKey,
                key = "CEA.Permission.List",
                value = JSONObject().put("token", token)
            )
            writeCeaFrame(out, openJson, "CEA session.open")
            val openReplyBytes = readNextCeaFrameWithGrace(input, CEA_READ_TIMEOUT_MS)
            val openReplyObj = openReplyBytes?.let { parseCeaReply(it) }
            val openedKey = openReplyObj?.optString("sessionKey")?.takeIf { it.isNotBlank() }
            openReplyObj?.optString("srcid")?.takeIf { it.isNotBlank() }?.let { activeDstId = it }

            if (openedKey != null && openReplyObj?.optJSONObject("payload")?.optString("status") == "200") {
                activeSessionKey = openedKey
                logger(LogTag.INFO, "CEA sessione aperta: $activeSessionKey")

                // Letture dati reali dell'auto: nessuna di queste cancella o modifica nulla.
                // Deliberatamente OMESSA: CEA.SmartApps.ClearTrip (vista nel traffico di
                // MyPeugeot) cancella i viaggi registrati dall'auto — non va replicata qui.
                val authedReads = listOf(
                    listOf("CEA.Configuration.VIN"),
                    listOf("CEA.Configuration.Privacy"),
                    listOf("CEA.SmartApps.TripCount")
                )
                for ((index, keys) in authedReads.withIndex()) {
                    if (closed) break
                    val reqJson = buildCeaGetQuery(activeDstId, activeSessionKey, keys)
                    writeCeaFrame(out, reqJson, "CEA authed #${index + 1}")
                    val replyBytes = readNextCeaFrameWithGrace(input, CEA_READ_TIMEOUT_MS) ?: break
                    parseCeaReply(replyBytes)
                }
            } else {
                logger(LogTag.ERR, "CEA session.open fallita (token scaduto o non valido?)")
            }
        } else {
            logger(LogTag.INFO, "Nessun token CEA fornito: solo letture pubbliche")
        }

        // Mantiene l'ascolto passivo per eventuali notifiche/eventi CEA, inviando un
        // keepalive periodico (come fa MyPeugeot ogni ~7s) finché il socket resta aperto
        var lastKeepalive = System.currentTimeMillis()
        while (!closed) {
            val frame = readNextCeaFrameWithGrace(input, CEA_READ_TIMEOUT_MS)
            if (frame != null) {
                parseCeaReply(frame)
            }
            val now = System.currentTimeMillis()
            if (now - lastKeepalive >= CEA_KEEPALIVE_MS) {
                lastKeepalive = now
                val keepaliveJson = buildCeaGetQuery(
                    activeDstId, activeSessionKey, listOf("CEA.Protocol.SupportedVersions")
                )
                writeCeaFrame(out, keepaliveJson, "CEA keepalive")
            }
        }
        return true
    }

    private fun buildCeaGetQuery(dstId: String, sessionKey: String, keys: List<String>): String {
        val queryArray = JSONArray()
        for (key in keys) {
            queryArray.put(JSONObject().put(key, ""))
        }
        return buildCeaFrameJson(dstId, sessionKey, "GET", queryArray)
    }

    private fun buildCeaSetQuery(dstId: String, sessionKey: String, key: String, value: Any): String {
        val queryArray = JSONArray().put(JSONObject().put(key, value))
        return buildCeaFrameJson(dstId, sessionKey, "SET", queryArray)
    }

    private fun buildCeaFrameJson(dstId: String, sessionKey: String, type: String, queryArray: JSONArray): String {
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        val payload = JSONObject()
            .put("type", type)
            .put("query", queryArray)

        return JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("ver", "1.0")
            .put("srcid", CEA_SRC_ID)
            .put("dstid", dstId)
            .put("sessionKey", sessionKey)
            .put("timestamp", now.toString())
            .put("payload", payload)
            .toString()
            .replace("\\/", "/") // org.json su Android scrive "\/": MyPeugeot no
    }

    private fun writeCeaFrame(out: DataOutputStream, json: String, label: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        val xor = body.fold(0) { acc, b -> acc xor (b.toInt() and 0xFF) }.toByte()
        val packet = ByteArrayOutputStream(3 + body.size + 1).apply {
            write(CEA_MAGIC.toInt())
            write((body.size ushr 8) and 0xFF)
            write(body.size and 0xFF)
            write(body)
            write(xor.toInt())
        }.toByteArray()

        synchronized(writeLock) {
            out.write(packet)
            out.flush()
        }
        logger(LogTag.TX, "$label: $json")
    }

    private fun readCeaFrame(input: InputStream): ByteArray? {
        // Sincronizza sul byte magico 0xA5 tollerando eventuale rumore iniziale
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b.toByte() == CEA_MAGIC) break
        }
        val lenBytes = readFully(input, 2) ?: return null
        val length = ((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)
        if (length <= 0 || length > MAX_FRAME_LENGTH) {
            logger(LogTag.ERR, "CEA: lunghezza frame non valida ($length)")
            return null
        }
        val bodyAndXor = readFully(input, length + 1) ?: return null
        val body = bodyAndXor.copyOfRange(0, length)
        val rxXor = bodyAndXor[length]
        val calcXor = body.fold(0) { acc, byte -> acc xor (byte.toInt() and 0xFF) }.toByte()
        if (rxXor != calcXor) {
            logger(LogTag.ERR, "CEA: XOR non valido (rx=$rxXor calc=$calcXor)")
        }
        logger(LogTag.RX, "CEA raw (${body.size} B): ${String(body, Charsets.UTF_8)}")
        return body
    }

    private fun readNextCeaFrameWithGrace(input: InputStream, timeoutMs: Int): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !closed) {
            if (input.available() > 0) {
                return readCeaFrame(input)
            }
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        logger(LogTag.INFO, "CEA: nessuna risposta entro ${timeoutMs} ms")
        return null
    }

    private fun parseCeaReply(body: ByteArray): JSONObject? {
        val rawText = String(body, Charsets.UTF_8)
        val start = rawText.indexOf('{')
        if (start < 0) return null
        return try {
            val obj = JSONObject(rawText.substring(start))
            val payload = obj.optJSONObject("payload")
            val status = payload?.optString("status") ?: "-"
            val type = payload?.optString("type") ?: "-"
            val sessionKey = obj.optString("sessionKey") ?: "-"
            logger(LogTag.INFO, "CEA $type status=$status sessionKey=$sessionKey")
            obj
        } catch (e: Exception) {
            logger(LogTag.ERR, "CEA JSON non valido: ${e.message}")
            null
        }
    }

    fun send(clear: ClearMessage) {
        val out = output ?: run {
            logger(LogTag.ERR, "Invio scartato (nessun stream di uscita): ${ProtocolConstants.messageName(clear.messageId)}")
            return
        }
        synchronized(writeLock) {
            try {
                val codec = FrameCodec(machine.encryption)
                val encoded = MessageCodec.encode(clear)
                val wire = codec.encode(encoded)
                logger(LogTag.TX, "msg ${ProtocolConstants.messageName(clear.messageId)} seq=${clear.sequence}")
                logger(LogTag.TX, "clear (${encoded.size} B): ${encoded.toHexString()}")
                logger(LogTag.TX, "frame (${wire.size} B): ${wire.toHexString()}")
                out.write(wire)
                out.flush()
            } catch (e: IOException) {
                logger(LogTag.ERR, "Invio fallito: ${e.message}")
            }
        }
    }

    fun sendActivation(): Boolean {
        val msg = machine.buildActivation() ?: run {
            logger(LogTag.ERR, "Attivazione non inviata: sessione non autenticata")
            return false
        }
        send(msg)
        return true
    }

    fun close() {
        closed = true
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private fun readFrame(input: InputStream): ByteArray? {
        val header = readFully(input, 4) ?: return null
        val length = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        if (length > MAX_FRAME_LENGTH) {
            logger(LogTag.ERR, "Errore protocollo: lunghezza frame $length superiore al massimo, chiusura connessione")
            return null
        }
        val body = readFully(input, length + 1) ?: return null
        return header + body
    }

    private fun readFully(input: InputStream, n: Int): ByteArray? {
        val buffer = ByteArray(n)
        var offset = 0
        while (offset < n) {
            val read = input.read(buffer, offset, n - offset)
            if (read < 0) return null
            if (read > 0) logger(
                LogTag.RX,
                "raw ($read B): " + buffer.copyOfRange(offset, offset + read).toHexString()
            )
            offset += read
        }
        return buffer
    }
}
