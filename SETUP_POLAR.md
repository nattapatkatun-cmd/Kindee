# ตั้งค่า Polar (Polar Loop → Polar Flow → Kindee)

ทำครั้งเดียว ใช้ได้เฉพาะบัญชี Kindee ที่ระบุใน `POLAR_OWNER_EMAIL`

1. **Polar:** เข้า https://admin.polaraccesslink.com ด้วยบัญชี Polar Flow ที่ใช้กับ Loop แล้วสร้าง client
   - Authorization callback / redirect URL: `https://nattapatkatun-cmd.github.io/Kindee/` (ต้องตรงทุกตัวอักษร รวม `/` ท้าย)
   - ถ้ามีตัวเลือกประเภทข้อมูล ให้เปิดการนอน, Nightly Recharge และ Cardio Load
2. ✅ (ทำแล้ว 2026-12-25) **Cloudflare KV:** สร้าง namespace ชื่อ `kindee-polar` แล้วผูกกับ worker `kindee` ด้วยชื่อตัวแปร `POLAR`
3. **Cloudflare → Variables and Secrets:**

   | ชื่อ | ชนิด | ค่า |
   |---|---|---|
   | `POLAR_CLIENT_ID` | Text | จากข้อ 1 |
   | `POLAR_CLIENT_SECRET` | **Secret** | จากข้อ 1 (ห้ามใส่ใน repo หรือส่งในแชท) |
   | `POLAR_OWNER_EMAIL` | Text | อีเมลที่ใช้ login Kindee |

4. ✅ (ทำแล้ว 2026-12-25) **Deploy** `worker/worker.js` เวอร์ชันใหม่ แล้วเปิด `/health` ต้องเห็น `"polar":true` เมื่อทำข้อ 3 ครบ
5. เปิด Kindee ใน **Safari/Chrome** (ไม่ใช่ไอคอนบนหน้าจอโฮม เพราะตอน Polar ส่งกลับอาจไปเปิดคนละหน้าต่าง)
   → Fitness → Sleep → การ์ด Polar → **เชื่อมต่อ** หลังเชื่อมแล้วใช้จากไอคอนหน้าจอโฮมได้ตามปกติ

## ข้อควรรู้

- การออกกำลังกาย: cardio เข้ามาเอง (แคลอรีจาก Polar) ส่วนเวทให้บันทึกท่าใน Kindee โดยเว้นเวลาได้ ระบบเติมเวลา/ชีพจรหลัง sync และคิดแคลอรีด้วยสูตรของแอป Polar ให้เฉพาะ session 30 วันล่าสุดที่ขึ้น Flow หลังเชื่อมต่อ

- Sync เองตอนเปิดแอปหรือสลับกลับเข้าแอป (เว้นอย่างน้อย 15 นาที) ข้อมูลใหม่จะมีเมื่อ Loop sync เข้า Polar Flow แล้ว
- ก้าวเดินใช้กฎเดียวกัน: ตัวเลขที่กรอกเองไม่ถูกทับ

- ชื่อฟิลด์และหน่วยตรวจกับเอกสาร AccessLink v3 แล้ว (2026-12-25) แต่ยังไม่ได้ทดสอบกับบัญชีจริง ถ้า Polar ส่งรูปแบบอื่นมา การ์ดจะขึ้นคำเตือนพร้อมชื่อฟิลด์ และไม่บันทึกส่วนที่อ่านไม่ได้
- token ของ Polar อยู่ได้ราว 1 ปี หมดแล้วต้องกดเชื่อมต่อใหม่
- ถ้าขึ้น `http 403` แปลว่ายังไม่ได้ยอมรับ consent ที่จำเป็นครบในบัญชี Polar
- ค่าที่กรอกเองไม่ถูกทับ Polar เติมเฉพาะช่องว่างและอัปเดตค่าที่ตัวเองเคยใส่
- ชีพจรจาก Polar เป็นค่าเฉลี่ยขณะหลับ เก็บแยกเป็น `nightHR` ไม่ใช้แทน Resting HR
