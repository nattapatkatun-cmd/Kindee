# งานค้างที่ต้องให้เจ้าของทำเอง

ข้อนี้มาจาก code review วันที่ 2026-12-06 แก้ใน repo อย่างเดียวไม่มีผล เพราะต้อง publish ใน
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

## หมายเหตุ dev environment

ใน cloud container ของ Claude ต้องรัน test แบบนี้ (เวอร์ชัน browser ที่ติดตั้งไว้ไม่ตรงกับ playwright-core):

```bash
TZ=Asia/Bangkok CHROMIUM_PATH=/opt/pw-browsers/chromium npm test
```
