# Building NurVPN / Qurish / Сборка

## English

1. Clone the repository:
```bash
git clone https://github.com/javoxir5543/NurVPN.git
cd NurVPN
```

2. Add `libbox.aar` (required):
The VPN core (`libbox.aar`) is not tracked in Git because of its size.
- Download `libbox.aar` from the **Releases** page.
- Put it in `app/libs/libbox.aar`.

3. Signing config — create `keystore.properties` in the project root:
```properties
storeFile=keystore/my-release.jks
storePassword=yourpassword
keyAlias=myalias
keyPassword=yourpassword
```

4. Build the release APK:
```bash
./gradlew assembleRelease
```

## O'zbekcha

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

## Русский

1. Клонируйте репозиторий:
```bash
git clone https://github.com/javoxir5543/NurVPN.git
cd NurVPN
```

2. Добавьте `libbox.aar` (обязательно):
VPN-ядро (`libbox.aar`) не хранится в Git из-за размера.
- Скачайте `libbox.aar` со страницы **Releases**.
- Положите его в `app/libs/libbox.aar`.

3. Настройка подписи — создайте `keystore.properties` в корне проекта:
```properties
storeFile=keystore/my-release.jks
storePassword=yourpassword
keyAlias=myalias
keyPassword=yourpassword
```

4. Соберите release APK:
```bash
./gradlew assembleRelease
```
