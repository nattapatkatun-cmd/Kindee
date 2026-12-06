# งานค้างที่ต้องให้เจ้าของทำเอง

สองข้อนี้มาจาก code review วันที่ 2026-12-06 แก้ใน repo อย่างเดียวไม่มีผล เพราะต้อง publish ใน
Firebase Console และ deploy ใน Cloudflare เอง จึงยังไม่ได้แก้ไฟล์จริง เขียนไว้เป็นข้อเสนอ
เมื่อจะทำ ให้แก้ไฟล์ใน repo ให้ตรงกับที่ deploy ด้วย ไม่งั้นไฟล์ใน repo กับของจริงจะไม่ตรงกัน

## 1. Storage rules ยังไม่เช็ค allowlist (ความเสี่ยงต่ำ–กลาง)

`storage.rules` ให้ทุกบัญชีที่ login ได้ (Google account ใดก็ได้) อัปโหลดไฟล์เข้า `users/{uid}`
ของตัวเองได้ ขณะที่ Firestore บังคับ `isAllowed()` (อยู่ใน `allowedEmails` และ `email_verified`)
คนนอก beta จึงใช้ Storage ของโปรเจกต์ได้ และเสียโควตา/ค่าใช้จ่ายของคุณ

ข้อเสนอ (Firebase Console → Storage → Rules แล้ว Publish ครั้งแรกจะถามสิทธิ์ cross-service ให้กด Allow):

```
match /users/{uid}/{allPaths=**} {
  allow read, write: if request.auth != null && request.auth.uid == uid
    && request.auth.token.email_verified == true
    && firestore.exists(/databases/(default)/documents/allowedEmails/$(request.auth.token.email.lower()));
}
```

## 2. Cloudflare Worker (`worker/worker.js`) — ต้อง deploy ใหม่และ bump `WORKER_VERSION`

1. **`checkAllowlist` ไม่บังคับ email_verified** ต่างจาก `isAllowed()` ใน Firestore
   แก้ได้ใน `verifyFirebaseToken` ด้วยการคืน `emailVerified: !!u.emailVerified` แล้วใน `handleGemini`
   ปฏิเสธเมื่อ `!user.emailVerified` (ตอนนี้ login ด้วย Google อย่างเดียว ซึ่ง verify อยู่แล้ว
   ความเสี่ยงจึงต่ำ แต่ถ้าเปิด Email/Password provider เมื่อไรจะกลายเป็นช่องโหว่)
2. **error ที่ไม่ใช่ rate limit ไม่คืนโควตา** เช่น request ผิดรูปแบบหรือรูปใหญ่เกิน
   (`return json({ error: data.error }, 200, cors)` ในลูป) ผู้ใช้จะเสีย 1 ครั้งจาก 20 ครั้งต่อวันทั้งที่ไม่ได้ผล
   ให้คืนค่า `used` เข้า KV ก่อน return เหมือนตอนที่ทุก key ล้มเหลว
3. **ตรวจ rate limit จากข้อความกว้างเกินไป:** `msg.includes('limit')` จับ error อย่าง
   "token limit exceeded" (input ยาวเกิน) เป็น rate limit แล้วไล่ลองทุก key โดยเปล่าประโยชน์
   ให้ใช้ `code === 429 || data.error.status === 'RESOURCE_EXHAUSTED'` แทน

## หมายเหตุ dev environment

ใน cloud container ของ Claude ต้องรัน test แบบนี้ (เวอร์ชัน browser ที่ติดตั้งไว้ไม่ตรงกับ playwright-core):

```bash
TZ=Asia/Bangkok CHROMIUM_PATH=/opt/pw-browsers/chromium npm test
```
