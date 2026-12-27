# NurVPN

**Android uchun zamonaviy VPN client** — Kotlin, Material 3, INCY uslubi.

[English](README.md) | [O'zbekcha](README.uz.md) | [Русский](README.ru.md)

![Kotlin](https://img.shields.io/badge/Kotlin-1.9.20-blueviolet?logo=kotlin)
![Android](https://img.shields.io/badge/Android-7.0%2B-green?logo=android)
![License](https://img.shields.io/badge/License-GPLv3-blue)
![Version](https://img.shields.io/badge/version-1.12.8-blue)

---

> **Eslatma:** Men **umuman dasturchi emasman** — bu sohaga **qiziqishim bor**. Bu loyiha **DeepSeek AI** (va boshqa AI yordamchilar) yordamida **o'rganish va shaxsiy foydalanish** uchun yaratilgan. Kodda xatolar yoki optimal bo'lmagan yechimlar bo'lishi mumkin. Pull request va yaxshilanishlar xush kelibsiz!

---

## Xususiyatlar

- **16+ ta protokol**: VLESS (Reality bilan), VMess, Trojan, Shadowsocks, ShadowsocksR, Hysteria2, TUIC, Juicity, WireGuard, AmneziaWG 1.x/2.x/3.x, MASQUE, AnyTLS, ShadowTLS, SSH, SOCKS5, HTTP/HTTPS proxy
- **Zamonaviy UI** — Material 3, qora-yashil + lime
- **Real-time trafik** — yuqoriga/pastga B/s
- **3 til**: O'zbek, Rus, Ingliz
- **Kun/tun rejimi**
- **Sevimlilar** — tez ulanish uchun
- **Ping test** — TCP + ICMP
- **Split Tunneling** — Whitelist/Blacklist
- **DNS leak + IPv6 himoya**
- **QR skaner** — link va AWG config
- **Ochiq manbalar** — 25+ bepul obuna (butunlay o'chirish mumkin)
- **AI Selector** — real ikki bosqichli test; faqat ishlaydigan server ulanadi (TOP-3 va ishlash foizi)
- **AI AWG / AI MASQUE** — real ikki bosqichli test; faqat eng tez ishlaydigan config ulanadi
- **Pauza/Davom etish** — notification panel
- **Quick Settings Tile** — control center
- **Crypt1 Dekoder** — `incy://crypt1/...` shifrlangan obunalarni ochish
- **Deep Links** — `incy://`, `crypt1://`, `nurvpn://` havolalari
- **Biometrik qulf** — shifrlangan obunalar uchun barmoq izi/yuz himoyasi
- **HWID** — incy-style qurilma identifikatsiyasi
- **Provayder nomi** — `profile-title` header'dan avtomatik o'qiladi

---

## 📸 Skrinshotlar

<p align="center">
  <img src="docs/screenshots/01_home_off.jpg" width="220">
  <img src="docs/screenshots/02_home_on.jpg" width="220">
  <img src="docs/screenshots/03_servers.jpg" width="220">
</p>

<p align="center">
  <img src="docs/screenshots/04_settings.jpg" width="220">
  <img src="docs/screenshots/05_security.jpg" width="220">
  <img src="docs/screenshots/06_sources.jpg" width="220">
</p>

<p align="center">
  <img src="docs/screenshots/07_sources2.jpg" width="220">
  <img src="docs/screenshots/08_ai_selector.jpg" width="220">
</p>

---

## O'rnatish

### APK yuklab olish

1. **Releases** bo'limiga o'ting
2. **NurVPN-v1.12.8-release.apk** ni yuklab oling
3. O'rnating

> **Google Play Protect ogohlantirishi?** NurVPN Google Play'dan tashqarida tarqatiladi, shuning uchun Play Protect *"Xavfli ilova bloklandi"* deb ko'rsatishi mumkin. **Baribir o'rnatish** / **Batafsil → Baribir o'rnatish** ni tanlang. Bu yon yuklangan (sideload) ilovalar uchun odatiy ogohlantirish, virus haqidagi xabar emas. Butunlay olib tashlash uchun ilovani Google Play'ga chiqarish yoki apellyatsiya yuborish kerak (Google Play developer akkaunti talab qilinadi):
> https://play.google.com/console/u/0/developers/playprotectappeal
> Tushuntiring: ochiq kodli VPN klient (GPLv3), zararli dastur yo'q, manba kodi ommaviy.

### Manbadan qurish

1. Repozitoriyni klonlash:
```bash
git clone https://github.com/javoxir5543/NurVPN.git
cd NurVPN
```

2. `libbox.aar` qo'shish (majburiy):
VPN yadrosi (`libbox.aar`) katta fayl bo'lgani uchun Git'da saqlanmaydi.
- **Releases** bo'limidan `libbox.aar` ni yuklab oling.
- `app/libs/libbox.aar` ga qo'ying.

3. Imzolash sozlamasi — loyiha ildizida `keystore.properties` yarating:
```properties
storeFile=keystore/my-release.jks
storePassword=yourpassword
keyAlias=myalias
keyPassword=yourpassword
```

4. Release APK yig'ish:
```bash
./gradlew assembleRelease
```

---

## Foydalanish

1. Ilovani oching
2. **Sozlamalar → Ochiq manbalar** → bepul obunani yoqing
3. Yoki **+ Qo'shish** → o'z VLESS/VMess/AWG linkingizni kiriting
4. **Asosiy tab** → server tanlang
5. **Play** tugmasini bosing → VPN ulanadi

---

## Texnologiya

- **Til**: Kotlin
- **UI**: Material 3 (XML layouts)
- **Core**: sing-box v1.14.3-lx.18 (libbox.aar)
- **QR**: ZXing
- **Min SDK**: 24 (Android 7.0)
- **Target SDK**: 34 (Android 14)
- **Arxitektura**: faqat arm64-v8a

---

## 🔐 Imzo

- **SHA-256**: `5C:07:01:E8:92:65:C8:55:66:60:0E:E1:1C:88:49:60:33:9F:3B:17:25:C3:52:29:0C:46:A6:4F:99:2D:47:B6`
- **Signer**: `CN=NurVPN Developer, OU=Development, O=NurVPN, L=Andijan, ST=Andijan, C=UZ`

---

## 📝 O'zgarishlar tarixi

### v1.12.8 (2026-12-27)

- AI Selector / ⚡ Tez ulash: BARCHA serverlar real ikki bosqichli testdan o'tadi; faqat ishlaydigan config ulanadi
- AI AWG / AI MASQUE: ikki bosqichli real test; o'lik configlar qizil ❌, ishlaydiganlar foiz bilan
- Xizmat holati UI'ga bevosita yetadi (TunnelState listener) — VPN ishlab turganda "ulanmagan" ko'rinmaydi
- Google Play Protect izohi va README EN/UZ/RU tillarida

### v1.9 – v1.12.7

- Versiyalar bo'ylab qo'shimchalar va tuzatishlar: MASQUE/WireGuard yaxshilanishlari, kill-switch, obuna limitlari, AI Selector va AI AWG/AI MASQUE real test oqimi, UI va barqarorlik tuzatishlari

### v1.8 (2026-10-15)

- **HWID tizimi** (incy-style) — salt + Build.* → SHA-256 → 30 belgi
- **VLESS REALITY**: `key_share: hybrid`, `fingerprint: chrome` majburiy
- **libbox.aar qayta yig'ildi** — sing-box v1.14.3-lx.18
- **MASQUE tuzatishlari** — MTU 1360 (#1, #2), 1420 (#3)
- **Split Tunneling** — tanlanganlar tepada ko'rinadi
- **YAML parser** — flat proxies qo'llab-quvvatlash
- **Provayder nomi** — `profile-title` header'dan o'qiladi
- **AWG Config** — checkbox muammosi tuzatildi
- **Tarjimalar** — UZ va RU to'liq (484 string)
- **Yangi keystore** (xavfsizlik yangilanishi — eski oshkor bo'lgan)

### v1.0

- Birinchi ommaviy versiya

---

## Hissa qo'shish

Pull request va issue'lar xush kelibsiz!

1. Fork qiling
2. Branch yarating
3. Commit qiling
4. Push qiling
5. Pull Request oching

---

## Litsenziya

**GNU General Public License v3.0** — batafsil: [LICENSE](LICENSE)

---

## Muallif

**Javohir** — [@javoxir5543](https://github.com/javoxir5543)

> **Dasturchi emasman** — bu sohaga **qiziqishim bor**. **DeepSeek AI** yordamida yaratilgan.

---

## Rahmat

- sing-box — VPN core
- ZXing — QR skaner
- **DeepSeek AI** — asosiy yordamchi
- Barcha ochiq manba obuna egalariga

Agar foydali bo'lsa — star bosing!

