# Güvenlik Kamerası

Eski bir Android telefonu **güvenlik kamerasına / bebek monitörüne** dönüştüren uygulama.
Bir telefon **KAMERA** olur (duvara asılır), başka bir telefon **ADMIN** olarak
internet üzerinden canlı **izler, dinler** ve kamerayı/mikrofonu uzaktan **açıp kapatır**.

## Özellikler
- 📷 **Canlı video + ses** (WebRTC, düşük gecikme). Aynı ağda olmak gerekmez.
- 🔌 **Arka planda / ekran kilitliyken** çalışır; ekranda görüntü göstermez (önplan servisi).
- 🔄 **Uzaktan kontrol:** kamera aç/kapa, mikrofon aç/kapa, ön/arka kamera.
- 🚶 **Hareket algılama** (düşük/orta/yüksek hassasiyet).
- 🔔 **Hareket bildirimi:** admin telefonunda uygulama kapalı/ekran kilitliyken bile
  sesli-titreşimli uyarı (arka planda uyarı servisi).
- 📱 **Cihaz durum paneli:** kamera-telefonun pil/şarj, boş depolama, ağ, model,
  Android sürümü, çalışma süresi, kamera/mikrofon durumu.
- 🔑 Admin girişi PIN korumalı (varsayılan `1234`).
- ⬆️ **İsteğe bağlı otomatik güncelleme** (GitHub Releases üzerinden; zorunlu değil).

## Nasıl çalışır?
- İki telefonda da aynı **oda kodu** girilir. Eşleştirme ücretsiz genel MQTT broker
  (`broker.emqx.io`) üzerinden yapılır; görüntü/ses doğrudan WebRTC ile akar (STUN + NAT geçişi).
- Oda kodunu gizli tutun; bağlantının tek anahtarı odur.

## Kurulum (son kullanıcı)
`Releases` bölümünden telefonunuzun mimarisine uygun APK'yı indirin:
- Çoğu telefon: `app-arm64-v8a-debug.apk`
- Çok eski telefon: `app-armeabi-v7a-debug.apk`
- Emülatör: `app-x86_64-debug.apk`

"Bilinmeyen kaynaklardan kuruluma" izin verip kurun.

## Derleme (geliştirici)
```
./gradlew :app:assembleDebug
```
APK'lar: `app/build/outputs/apk/debug/`

Gereksinimler: JDK 17, Android SDK (compileSdk 37), minSdk 26.

## Yasal uyarı
Bu uygulamayı yalnızca **kendi cihazlarınızda** ve kaydını/izlemesini yaptığınız
ortamdaki kişilerin **bilgisi ve rızasıyla** kullanın. Başkalarını gizlice izlemek
veya dinlemek birçok ülkede suçtur.
