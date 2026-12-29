# กินดีบนนาฬิกา (Wear OS)

แอปสำหรับ Galaxy Watch (Wear OS 5 ขึ้นไป) ใช้บันทึกน้ำ และยกเวทตามแผนของวัน พร้อมสั่นเมื่อหมดเวลาพัก
คุยกับ Firebase โดยตรง ไม่ต้องมีมือถืออยู่ใกล้ รูปแบบข้อมูลอยู่ใน [`../WATCH.md`](../WATCH.md)

## ติดตั้งครั้งแรก (Mac)

ต้องเอาโค้ดฝั่งเว็บที่รองรับนาฬิกาขึ้นเว็บจริงก่อน แล้วเปิดแอปกินดีบนมือถือหนึ่งครั้ง เพื่อให้มันส่งแผนขึ้นมา

### 1. เตรียมเครื่อง Mac
1. ติดตั้ง [Android Studio](https://developer.android.com/studio) รุ่นล่าสุด
2. เปิดโฟลเดอร์ `android` นี้ (ไม่ใช่โฟลเดอร์นอกสุด) แล้วรอให้ Sync เสร็จ
3. เมนู **Build → Assemble Project** หนึ่งครั้ง เพื่อให้ Android Studio สร้างกุญแจเซ็นแอปของเครื่องนี้

### 2. ลงทะเบียนแอปใน Firebase
1. ใน Terminal รันคำสั่งนี้ แล้วคัดลอกบรรทัด `SHA1:`
   ```bash
   "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool" -list -v \
     -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android
   ```
2. เปิด [Firebase Console](https://console.firebase.google.com/project/kindee-f0cc1/settings/general)
   → **Project settings → General → Your apps → Add app → Android**
3. กรอก
   - Package name: `io.github.nattapatkatun_cmd.kindee`
   - SHA-1: ค่าจากข้อ 1 (ถ้าไม่ใส่ จะล็อกอิน Google ไม่ได้)
4. กด Register แล้วโหลด `google-services.json` ไปวางที่ `android/wear/google-services.json`
   ไฟล์นี้ถูกตั้งไม่ให้ขึ้น git ขั้นตอนที่เหลือในหน้าเว็บกดข้ามได้

### 3. ต่อนาฬิกากับ Mac
1. นาฬิกา: **Settings → About watch → Software information** แตะ **Software version** 7 ครั้ง
2. นาฬิกา: **Settings → Developer options** เปิด **ADB debugging** และ **Wireless debugging**
   โดยนาฬิกาและ Mac ต้องอยู่ Wi-Fi เดียวกัน
3. นาฬิกา: ใน Wireless debugging แตะ **Pair new device** จะเห็นรหัสและ IP:port
4. Mac: Android Studio → **Device Manager → Pair Devices Using Wi-Fi → Pair using pairing code** ใส่รหัส
5. เลือกนาฬิกาจากรายการอุปกรณ์ เลือก configuration `wear` แล้วกด **Run ▶**

ติดตั้งเสร็จแล้วปิด Wireless debugging ได้ เพื่อประหยัดแบต

### 4. บนนาฬิกา
เปิดแอป **กินดี** → เข้าสู่ระบบด้วย Google **บัญชีเดียวกับบนมือถือ** บัญชีนี้ต้องอยู่ในนาฬิกาแล้ว

## อัปเดตแอป
ดึงโค้ดใหม่ ต่อนาฬิกา แล้วกด Run ▶ ใช้ Mac เครื่องเดิม เพราะกุญแจเซ็นอยู่ในเครื่องนั้น
ถ้าเปลี่ยนเครื่อง ให้คัดลอก `~/.android/debug.keystore` ไปด้วย หรือเพิ่ม SHA-1 ใหม่ใน Firebase แล้วลบแอปเก่าก่อนลง

## ข้อควรรู้
- แอปไม่เริ่มบันทึก exercise ของนาฬิกา เพราะ Wear OS ให้บันทึกได้ทีละแอป และจะไปหยุดของ Samsung Health
  เวลาและหัวใจมาจาก Polar ตามเดิม
- BPM บนหน้าบันทึกเซ็ตอ่านจากเซนเซอร์นาฬิกาโดยตรงเฉพาะตอนเปิดหน้านั้น ใช้แสดงอย่างเดียว ไม่ถูกบันทึก
  ถ้าไม่ให้สิทธิ์หรือยังวัดไม่ได้ จะไม่แสดง
- ถ้าไม่มีเน็ต กดบันทึกได้ตามปกติ ข้อมูลเก็บในนาฬิกาและส่งเองเมื่อมีเน็ต อย่าลบแอปก่อนส่งเสร็จ
- ปิดแอประหว่างยก เซ็ตที่ทำแล้วไม่หาย และยังสั่นเมื่อหมดเวลาพัก
- **เปลี่ยนท่า** ในหน้าเซ็ต และ **เพิ่มท่า** ท้ายรายการ เลือกได้จากท่าทั้งหมดในกินดี (รวมท่าที่เพิ่มเองบนมือถือ) ไม่ต้องมีแผนก็เริ่มได้
  เซ็ตที่ทำไปแล้วยังอยู่กับท่าเดิม และแผนบนมือถือไม่เปลี่ยน
- Tile **น้ำและยกเวท**: ปัดจากหน้าปัด กดค้างที่ Tile แล้วเพิ่ม กด +250 / +500 ได้โดยไม่ต้องเปิดแอป ส่วนปุ่มล่างเปิดแผนวันนี้
  หรือท่าที่ยกค้างอยู่
- ไอคอนบนหน้าปัดแปลว่ามีเวทที่ยังไม่ได้กดจบ ถ้าไม่มีเซ็ตใหม่ 3 นาทีหลังหมดเวลาพัก นาฬิกาจะเตือนให้จบหนึ่งครั้ง
  โดยไม่บันทึกหรือทิ้งให้เอง

## แอปมือถือ "กินดี ซิงค์" (Fold 8)
อ่าน Health Connect แล้วส่งเข้ากินดี 2 อย่าง: น้ำหนักจากตาชั่ง และชีพจรขณะพักที่คำนวณจากหัวใจของ Samsung Health
ใช้ชื่อแพ็กเกจและ `google-services.json` เดียวกับนาฬิกา ไม่ต้องเพิ่มอะไรใน Firebase ถ้า build จาก Mac เครื่องเดิม

1. ลงบนเครื่องที่มีแอปตาชั่งและ Samsung Health เปิด **Developer options → USB debugging** (หรือ Wireless debugging) แล้วต่อกับ Mac
2. เลือก configuration `phone` แล้วกด **Run ▶** หรือตั้ง `ANDROID_SERIAL` เป็นมือถือ แล้วรัน `./gradlew :phone:installDebug`
3. เปิดแอป เข้าสู่ระบบด้วยบัญชีเดียวกับในกินดี แล้วกด **อนุญาต Health Connect** ให้ครบทุกข้อ
4. ถ้ามีตาชั่งหลายแอป เลือกหนึ่งแอป (ถ้ามี arboleaf จะเลือกให้)

- น้ำหนักใช้ค่าแรกของวัน ไม่ทับค่าที่กรอกเอง ถ้าต่างจากครั้งก่อนมาก กินดีจะถามก่อน
- ชีพจรขณะพักส่งเมื่อจบวัน และเข้ากินดีเฉพาะวันที่มีข้อมูลการนอนอยู่แล้วแต่ยังไม่ได้กรอกค่าเอง
- ห้ามลงแอปนี้บนนาฬิกา หรือแอปนาฬิกาบนมือถือ เพราะชื่อแพ็กเกจเดียวกันจะทับกัน

## สำหรับคนแก้โค้ด
```bash
./gradlew :core:test :wear:testDebugUnitTest :wear:assembleDebug \
  :phone:testDebugUnitTest :phone:assembleDebug
```
- `core` คือตรรกะล้วน ไม่พึ่ง Android `wear` คือแอปนาฬิกา `phone` คือแอปมือถือ ส่วน `shared` คือไฟล์ที่ทั้งสองแอปใช้ร่วมกัน
- ภาพทุกหน้าจอจากการรันเทสต์อยู่ใน `wear/build/screens` และ `phone/build/screens`
- ห้ามเปลี่ยน `applicationId` เพราะลงทะเบียนไว้กับ Firebase แล้ว
