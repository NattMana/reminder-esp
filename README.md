# ระบบแจ้งเตือนทั่วไป (General Reminder System)

แพลตฟอร์มแจ้งเตือนแบบ **Offline-First** ที่เชื่อมต่อและซิงก์ข้อมูลข้ามอุปกรณ์แบบเรียลไทม์ระหว่าง **แอปพลิเคชันมือถือ Android**, **หน้าจอตั้งโต๊ะอัจฉริยะ ESP32-2432S028R ("CYD" 2.8" Touch Display)** และ **ระบบคลาวด์ Supabase** พร้อมหน้าจอหลักสไตล์ **16-bit Pixel Art** ใต้ต้นโพธิ์ที่เปลี่ยนบรรยากาศตามช่วงเวลาของวัน

---

## ภาพรวมสถาปัตยกรรมระบบ (System Architecture)

```mermaid
flowchart LR
    subgraph Android["Android Mobile App (Kotlin / Compose)"]
        A_UI["Material 3 UI\nTimePicker / DatePicker"]
        A_DB["Room Local DB (v2)\nOffline Action Queue"]
        A_ALM["AlarmManager\nExact Notifications"]
        A_BLE["BLE Provisioner"]
        A_UI --> A_DB
        A_DB --> A_ALM
    end

    subgraph Cloud["Supabase Cloud (Free Tier)"]
        S_AUTH["Supabase Auth\n(Username/Password)"]
        S_PG["PostgreSQL + Strict RLS\nUUIDv5 & Sync RPCs"]
        S_EF["Edge Functions\nDevice Pairing & 24h JWT"]
    end

    subgraph ESP32["ESP32-2432S028R (CYD 240x320 LVGL 8.3)"]
        E_UI["7 Screens + 16-bit Pixel Art\n4 Buddha Poses & Bodhi Tree"]
        E_FS["LittleFS + NVS\nOffline Storage"]
        E_SCH["Core 1 Scheduler (1 Hz)\nAlert & DAC Audio"]
        E_SYNC["Core 0 Wi-Fi HTTPS Sync"]
        E_UI --> E_FS
        E_FS --> E_SCH
    end

    A_BLE -- "1. จับคู่ครั้งแรกผ่าน BLE\n(ส่ง Wi-Fi + One-Time Token)" --> ESP32
    A_DB <-- "2. HTTPS RPC\nsync_push / sync_pull" --> S_PG
    E_SYNC <-- "3. HTTPS RPC\nsync_pull / occurrence_action" --> S_PG
    Android --> S_AUTH
    Android --> S_EF
    ESP32 --> S_EF
```

---

## ฟีเจอร์หลัก (Key Features)

### 1. แอปพลิเคชันมือถือ Android (`android/`)
- **เข้าสู่ระบบง่ายโดยไม่ต้องผูกบัตรหรือเครดิตคลาวด์:** สมัครและเข้าสู่ระบบด้วย **Username + Password** เพื่อผูกบัญชีกับจอ ESP32 (1 บัญชีใช้ได้หลายเครื่อง Android และผูกจอ ESP32 ได้ 1 เครื่อง)
- **ทำงานแบบ Offline-First 100%:** สร้าง แก้ไข เปิด/ปิด ทำซ้ำ และลบรายการแจ้งเตือนได้แม้ไม่มีอินเทอร์เน็ต ข้อมูลถูกเก็บใน `Room Database` และซิงก์ขึ้นคลาวด์อัตโนมัติเมื่อออนไลน์
- **การตั้งเวลาและรูปแบบความถี่ครบถ้วน:**
  - เลือกเวลาและวันที่ผ่าน **หน้าปัดนาฬิกา 24 ชั่วโมง (`TimePicker`)** และ **ปฏิทิน (`DatePicker`)** โดยไม่ต้องพิมพ์ข้อความเอง
  - รองรับการแจ้งเตือน **หลายเวลาต่อวัน**, **รายวัน (`DAILY`)**, **เลือกวันในสัปดาห์ (`SPECIFIC_DAYS`)**, **ทุกๆ N วัน (`INTERVAL_DAYS`)** และ **ทุกๆ N นาที (`INTERVAL_MINUTES` ตั้งแต่ 1–720 นาที พร้อมกำหนดช่วงเวลาเริ่ม–สิ้นสุดของวัน)**
- **เทมเพลตสำเร็จรูปและสร้างเองได้:** ยา (`Medication`), ออกกำลังกาย (`Exercise`), ดื่มน้ำ (`Water`), ประชุม (`Meeting`), อ่านหนังสือ (`Reading`) และเทมเพลตที่ผู้ใช้กำหนดฟิลด์เอง (`Custom Templates`)
- **ระบบแจ้งเตือนและปุ่มจัดการร่วม (Shared Action State):**
  - แจ้งเตือนแม่นยำด้วย `AlarmManager` รองรับขณะล็อกหน้าจอ และแสดงหลายรายการพร้อมกันได้ในหน้าเดียว
  - ปุ่มจัดการ: **ทำเสร็จแล้ว (`Completed`)**, **เลื่อนปลุก +10 นาที (`Snooze`)**, **ปิดเตือนรอบนี้ (`Dismiss`)**, และ **ปิดเตือนทั้งวันนี้ (`Dismiss for Today`)**
  - รองรับ **แจ้งเตือนซ้ำ (`Repeat Notification`)** และ **แจ้งเตือนย้อนหลังเมื่อเปิดเครื่อง (`Missed Grace Period` ภายใน 1 ชั่วโมง)**

### 2. หน้าจอตั้งโต๊ะ ESP32-2432S028R ("CYD") (`firmware-esp32/`)
- **หน้าหลักศิลปะพิกเซล 16-bit (`ART_HOME`):**
  - **ฉากต้นโพธิ์ 4 ช่วงเวลา:** เปลี่ยนฉากพื้นหลังอัตโนมัติตามเวลาจริง (`เช้า`, `กลางวัน`, `เย็น`, `ค่ำ`) พร้อมใบไม้ร่วงและหิ่งห้อยในยามค่ำคืน (หรือเลือกฉากเองได้ในหน้าตั้งค่า)
  - **องค์พระพุทธเจ้า Pixel Art ครบ 4 ท่าตามต้นฉบับ:**
    1. **นั่งสมาธิ (`MEDITATION`)**
    2. **ท่ายืน (`STAND`)**
    3. **ประทานพร (`BLESSING`)**
    4. **นอน (`SLEEP` / ปางไสยาสน์บนฐานบัว)**
  - **แอนิเมชันมีชีวิตชีวาและลื่นไหล:**
    - แอนิเมชัน **Idle หายใจเข้า–ออก** อย่างนุ่มนวลในทุกท่า พร้อม **แสงประภามณฑลสีทองสว่างคงที่**
    - **แตะที่องค์พระบนหน้าจอ** เพื่อสลับท่าได้ทันทีด้วยแอนิเมชัน **50 FPS Cross-Dissolve + ขยับสรีระตามทิศทางท่า** (หน่วงการเขียน Flash ไปทำหลังแอนิเมชันจบเพื่อไม่ให้กระตุก)
    - **เปลี่ยนท่าอัตโนมัติทุกๆ 2 ชั่วโมง** และรีเซ็ตเวลานับใหม่ทุกครั้งที่ผู้ใช้แตะเปลี่ยนท่าเอง
  - **นาฬิกาหน้าหลักสไตล์ 16-bit Pixel Art (`102 × 34 px`):** ตัวเลขพิกเซลขนาดใหญ่ ไล่เฉดสีครีม–ทอง ตัดขอบเข้ม พื้นหลังโปร่งใส 100% กลมกลืนกับฉากใบโพธิ์
- **ทำงานและแจ้งเตือนแบบ Offline บนบอร์ดได้เอง:**
  - แยกการทำงาน 2 คอร์บน ESP32: **Core 1** รันตัวเช็กเวลาแจ้งเตือนความแม่นยำ 1 วินาที (`SchedulerTask`) แยกขาดจากงานซิงก์ Wi-Fi HTTPS บน **Core 0** (`CloudSyncTask`)
  - เมื่อถึงเวลาแจ้งเตือน จะตัดเข้าหน้า **Full-Screen Alert** ทันที กดรับทราบจากบนจอ ESP32 หรือบนมือถือก็ได้ สถานะจะซิงก์หากันอัตโนมัติ
  - คืนหน่วยความจำ Bluetooth (`~65 KB DRAM`) ทันทีหลังจากจับคู่ Wi-Fi เสร็จ เพื่อให้ระบบ UI และ TLS ทำงานเสถียรบนบอร์ดที่ไม่มี PSRAM

### 3. ระบบคลาวด์ ความปลอดภัย และการจัดการข้อมูล (`supabase/`)
- **จำกัดประวัติแจ้งเตือน 30 รายการล่าสุด:** ทั้งบน Supabase (ตัดอัตโนมัติด้วย Database Trigger), แอป Android และ `LittleFS` บน ESP32 เพื่อประหยัดพื้นที่ Free Tier และหน่วยความจำบนบอร์ด
- **การแก้ปัญหาข้อมูลชนกัน (Conflict Resolution):**
  - ข้อมูลตั้งค่ารายการแจ้งเตือนใช้ระบบ **Last-Write-Wins (LWW)**
  - สถานะการกดรับทราบในแต่ละรอบใช้ **`UUIDv5` แบบ Deterministic** ร่วมกับลำดับสถานะแบบย้อนกลับไม่ได้ (สถานะจบแล้วอย่าง `COMPLETED` หรือ `DISMISSED` จะไม่ถูกเขียนทับด้วยข้อมูลเก่าที่ซิงก์มาทีหลัง)
- **ความปลอดภัยสูงสุด (Strict RLS & Zero Service Key on Clients):**
  - แยกข้อมูลแต่ละบัญชีด้วย PostgreSQL Row-Level Security (RLS)
  - จอ ESP32 ใช้โทเคนเฉพาะอุปกรณ์ (`Device JWT` อายุ 24 ชั่วโมง ต่ออายุอัตโนมัติ) โดยไม่มีการฝัง `SUPABASE_SERVICE_ROLE_KEY` ไว้ในแอปหรือเฟิร์มแวร์

---

## โครงสร้างโปรเจกต์ (Directory Structure)

```text
reminder/
├── android/                                           # แอปพลิเคชัน Android (Kotlin, Jetpack Compose, Room v2, BLE)
│   └── app/src/main/java/com/reminder/general/
│       ├── data/                                      # Room Entities, DAO, Migration 1->2, Repository
│       ├── domain/                                    # Models, ScheduleCalculator (รองรับ INTERVAL_MINUTES), UUIDv5
│       ├── network/                                   # Supabase Auth, PostgREST RPC SyncManager, BLE Provisioning
│       ├── scheduler/                                 # AlarmScheduler, Receiver, BootReceiver, NotificationHelper
│       └── ui/                                        # MainScreen, ReminderEditorSheet (Time/Date Pickers), AlertActivity
├── firmware-esp32/                                    # เฟิร์มแวร์ ESP32-2432S028R (PlatformIO, Arduino, LVGL 8.3)
│   ├── assets/                                        # ภาพต้นฉบับ Pixel Art องค์พระ 4 ท่า และฉากต้นโพธิ์ 4 ช่วงเวลา
│   ├── include/lv_conf.h                              # ตั้งค่า LVGL 8.3 สำหรับ SRAM 520KB (No PSRAM)
│   ├── partitions_cyd_4mb.csv                         # พาร์ทิชัน Flash 4MB (App ~2.5MB + LittleFS ~1.4MB)
│   ├── src/
│   │   ├── core/                                      # Models, StorageManager (LittleFS/NVS), Core 1 Scheduler, UUIDv5
│   │   ├── fonts/                                     # ฟอนต์ภาษาไทย + อังกฤษสำหรับ LVGL (14px / 18px)
│   │   ├── hal/                                       # ไดรเวอร์จอ ILI9341/ST7789, ทัช XPT2046, เสียง DAC GPIO26, เวลา NTP/DS3231
│   │   ├── net/                                       # BLE Provisioner & Wi-Fi HTTPS CloudSync
│   │   └── ui/                                        # หน้าจอ UI ทั้งหมด, Pixel Art Clock, PetSlot และสไปรต์ 4 ท่า
│   └── tools/                                         # สคริปต์ Python แปลงสไปรต์ 4 ท่า, ฉากต้นโพธิ์ และฟอนต์ภาษาไทย
├── supabase/                                          # โครงสร้างฐานข้อมูลและ Edge Functions บน Supabase
│   ├── migrations/
│   │   ├── 20261224000001_schema_and_rls.sql          # ตารางข้อมูลหลัก, UUIDv5, Indexes และนโยบาย RLS
│   │   ├── 20261224000002_sync_rpcs_and_retention.sql # ฟังก์ชัน RPC ซิงก์ข้อมูลและการจัดการรอบแจ้งเตือน
│   │   └── 20261225000003_minute_intervals_and_30_history.sql # รองรับแจ้งเตือนทุก N นาที และจำกัดประวัติ 30 รายการล่าสุด
│   └── functions/                                     # Edge Functions: device-pair-init, device-pair-complete, device-token-refresh
├── tests/
│   └── verify_e2e_contracts.py                        # ชุดตรวจสอบความตรงกันของ UUIDv5, BLE, RPC และความปลอดภัยข้ามแพลตฟอร์ม
└── reminder-debug.apk                                 # ไฟล์ติดตั้งแอป Android ล่าสุดพร้อมใช้งาน
```

---

## ข้อมูลฮาร์ดแวร์ ESP32-2432S028R ("CYD")

| ส่วนประกอบ | ขาสัญญาณ / การเชื่อมต่อ | รายละเอียด |
| :--- | :--- | :--- |
| **หน้าจอ TFT 2.8" (`240×320`)** | `HSPI` (`MOSI=13, SCLK=14, CS=15, DC=2, BL=21`) | รองรับทั้งรุ่น 1-USB (`ILI9341_2`) และ 2-USB (`ST7789`) |
| **ทัชสกรีน (`XPT2046`)** | `VSPI` (`CLK=25, MISO=39, MOSI=32, CS=33, IRQ=36`) | อ่านค่าพิกัดแบบกรอง Median ลดสัญญาณรบกวน |
| **ระบบเสียง (`SC8002B`)** | `GPIO 26 (DAC2)` → ขั้วขาว 2 ขา `SPEAKER (P3)` | ต่อลำโพงแยก `8Ω 0.5W–1W` หัวปลั๊ก `1.25mm` (ถ้าไม่ต่อยังใช้งานแจ้งเตือนบนจอได้ปกติ) |
| **โมดูลเวลาเสริม (`DS3231` RTC)** | ขั้ว `CN1` (`SDA=27, SCL=22, 3V3, GND`) | *ทางเลือกเสริม* สำหรับจำเวลาเมื่อไฟดับและไม่มี Wi-Fi พร้อมกัน (ปกติซิงก์เวลา `Asia/Bangkok` ผ่าน NTP อัตโนมัติ) |

---

## วิธีบิลด์และติดตั้งใช้งาน (Build & Deployment)

### 1. แอปพลิเคชัน Android
- **ติดตั้งไฟล์ APK ทันที:** นำไฟล์ `reminder-debug.apk` ในโฟลเดอร์หลักไปติดตั้งลงมือถือ Android (รองรับการอัปเกรดทับแอปเดิมโดยข้อมูลไม่หายผ่าน Room Migration `1 → 2`)
- **การบิลด์ใหม่จากซอร์สโค้ด (JDK 17):**
  1. ตั้งค่า `SUPABASE_URL` และ `SUPABASE_ANON_KEY` ในไฟล์ `android/local.properties`
  2. รันคำสั่งบิลด์ด้วย Gradle:
     ```powershell
     .\.android-build-tools\gradle-8.9\bin\gradle.bat -p android assembleDebug testDebugUnitTest
     ```

### 2. เฟิร์มแวร์ ESP32-2432S028R (PlatformIO)
- สำหรับบอร์ดรุ่นมาตรฐาน **1 พอร์ต Micro-USB (`ILI9341`)**:
  ```powershell
  pio run -d firmware-esp32 -e cyd_ili9341_1usb -t upload
  ```
- สำหรับบอร์ดรุ่น **2 พอร์ต USB (`ST7789`)**:
  ```powershell
  pio run -d firmware-esp32 -e cyd_st7789_2usb -t upload
  ```

### 3. ขั้นตอนเริ่มต้นใช้งานและจับคู่อุปกรณ์
1. เปิดแอป Android ไปที่แท็บ **ตั้งค่า (`Settings`)** → สมัครหรือเข้าสู่ระบบด้วย **Username & Password**
2. เสียบไฟให้บอร์ด ESP32 (หากยังไม่เคยจับคู่ บอร์ดจะกระจายสัญญาณบลูทูธชื่อ `GRS-CYD-XXXX`)
3. ในแอป Android กดปุ่ม **จับคู่จอ ESP32 ผ่านบลูทูธ (BLE)** → เลือกอุปกรณ์ `GRS-CYD-XXXX` → กรอกชื่อและรหัสผ่าน **Wi-Fi 2.4GHz** แล้วกดยืนยัน
4. บอร์ด ESP32 จะเชื่อมต่อ Wi-Fi ผูกเข้ากับบัญชีของคุณ และซิงก์รายการแจ้งเตือนทั้งหมดขึ้นหน้าจอโดยอัตโนมัติ

### 4. การตรวจสอบความถูกต้องของระบบข้ามแพลตฟอร์ม
สามารถรันสคริปต์ตรวจสอบสัญญาการเชื่อมต่อ (`UUIDv5`, โครงสร้าง JSON BLE, พารามิเตอร์ RPC และความปลอดภัยของคีย์) ได้ด้วยคำสั่ง:
```powershell
python tests/verify_e2e_contracts.py
```
