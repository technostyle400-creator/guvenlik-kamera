package com.guvenlik.kamera

import android.util.Log
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.util.UUID

/**
 * Ücretsiz genel MQTT broker üzerinden basit sinyalleşme + olay kanalı.
 * Kanallar (oda kodu başına):
 *   base/cam  -> kameraya giden sinyal (admin yazar, kamera dinler)
 *   base/adm  -> admin'e giden sinyal (kamera yazar, admin dinler)
 *   base/evt  -> olaylar: hareket/ses uyarıları (kamera yazar, admin & uyarı servisi dinler)
 */
class Signaling(
    roomCode: String,
    private val role: Role,
    private val onMessage: (topic: String, json: JSONObject) -> Unit,
    private val onReady: () -> Unit = {},
    private val onLost: (String) -> Unit = {}
) {
    enum class Role { CAM, ADMIN, ALERT }

    private val tag = "Signaling"
    private val base = "guvenlikcam/v1/$roomCode"
    private val camTopic = "$base/cam"
    private val admTopic = "$base/adm"
    private val evtTopic = "$base/evt"

    private val myTopic = if (role == Role.CAM) camTopic else admTopic
    private val peerTopic = if (role == Role.CAM) admTopic else camTopic

    private val subscribeTopics: Array<String> = when (role) {
        Role.CAM -> arrayOf(camTopic)
        Role.ADMIN -> arrayOf(admTopic, evtTopic)
        Role.ALERT -> arrayOf(evtTopic)
    }

    private val brokers = listOf(
        "ssl://broker.emqx.io:8883",
        "ssl://broker.hivemq.com:8883"
    )
    private var brokerIndex = 0
    private var client: MqttAsyncClient? = null
    @Volatile private var closed = false

    fun connect() {
        closed = false
        connectTo(brokerIndex)
    }

    private fun connectTo(index: Int) {
        if (closed) return
        val url = brokers[index % brokers.size]
        val id = "gk-${role.name.first().lowercaseChar()}-" + UUID.randomUUID().toString().take(8)
        try {
            val c = MqttAsyncClient(url, id, MemoryPersistence())
            client = c
            val opts = MqttConnectOptions().apply {
                isCleanSession = true
                isAutomaticReconnect = false
                connectionTimeout = 15
                keepAliveInterval = 30
            }
            c.setCallback(object : MqttCallback {
                override fun connectionLost(cause: Throwable?) {
                    Log.w(tag, "connectionLost: ${cause?.message}")
                    if (closed) return
                    onLost(cause?.message ?: "bağlantı koptu")
                    brokerIndex = (brokerIndex + 1) % brokers.size
                    retryLater()
                }

                override fun messageArrived(topic: String, message: MqttMessage) {
                    try {
                        onMessage(topic, JSONObject(String(message.payload, Charsets.UTF_8)))
                    } catch (e: Exception) {
                        Log.w(tag, "bozuk mesaj", e)
                    }
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            })
            c.connect(opts, null, object : org.eclipse.paho.client.mqttv3.IMqttActionListener {
                override fun onSuccess(asyncActionToken: org.eclipse.paho.client.mqttv3.IMqttToken?) {
                    if (closed) { try { c.disconnect() } catch (_: Exception) {}; return }
                    try {
                        subscribeTopics.forEach { c.subscribe(it, 1) }
                        Log.i(tag, "bağlandı: $url  dinlenen: ${subscribeTopics.joinToString()}")
                        onReady()
                    } catch (e: Exception) {
                        Log.e(tag, "subscribe hata", e)
                    }
                }

                override fun onFailure(t: org.eclipse.paho.client.mqttv3.IMqttToken?, e: Throwable?) {
                    Log.w(tag, "bağlantı başarısız ($url): ${e?.message}")
                    if (closed) return
                    brokerIndex = (brokerIndex + 1) % brokers.size
                    retryLater()
                }
            })
        } catch (e: MqttException) {
            Log.e(tag, "client oluşturulamadı", e)
            if (!closed) retryLater()
        }
    }

    private fun retryLater() {
        if (closed) return
        Thread {
            try { Thread.sleep(3000) } catch (_: InterruptedException) {}
            if (!closed) connectTo(brokerIndex)
        }.start()
    }

    /** Sinyal mesajı (offer/answer/ice/cmd) karşı tarafa. */
    fun send(json: JSONObject) = publish(peerTopic, json)

    /** Olay (hareket/ses) yayını — admin ve uyarı servisi dinler. */
    fun sendEvent(json: JSONObject) = publish(evtTopic, json)

    private fun publish(topic: String, json: JSONObject) {
        val c = client ?: return
        try {
            if (c.isConnected) {
                c.publish(topic, MqttMessage(json.toString().toByteArray(Charsets.UTF_8)).apply { qos = 1 })
            }
        } catch (e: Exception) {
            Log.w(tag, "gönderilemedi", e)
        }
    }

    fun isEventTopic(topic: String) = topic == evtTopic

    fun close() {
        closed = true
        try { client?.disconnect() } catch (_: Exception) {}
        try { client?.close() } catch (_: Exception) {}
        client = null
    }
}
