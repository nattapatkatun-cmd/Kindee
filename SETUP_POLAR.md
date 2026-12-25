# ตั้งค่า Polar (Polar Loop → Polar Flow → Kindee)

ทำครั้งเดียว ใช้ได้เฉพาะบัญชี Kindee ที่ระบุใน `POLAR_OWNER_EMAIL`

1. **Polar:** เข้า https://admin.polaraccesslink.com ด้วยบัญชี Polar Flow ที่ใช้กับ Loop แล้วสร้าง client
   - Authorization callback / redirect URL: `https://nattapatkatun-cmd.github.io/Kindee/` (ต้องตรงทุกตัวอักษร รวม `/` ท้าย)
   - ถ้ามีตัวเลือกประเภทข้อมูล ให้เปิดการนอน, Nightly Recharge และ Cardio Load
2. **Cloudflare KV:** สร้าง namespace ชื่อ `kindee-polar` แล้วผูกกับ worker `kindee` ด้วยชื่อตัวแปร `POLAR`
3. **Cloudflare → Variables and Secrets:**

   | ชื่อ | ชนิด | ค่า |
   |---|---|---|
   | `POLAR_CLIENT_ID` | Text | จากข้อ 1 |
   | `POLAR_CLIENT_SECRET` | **Secret** | จากข้อ 1 (ห้ามใส่ใน repo หรือส่งในแชท) |
   | `POLAR_OWNER_EMAIL` | Text | อีเมลที่ใช้ login Kindee |

4. **Deploy** `worker/worker.js` เวอร์ชันใหม่ แล้วเปิด `/health` ต้องเห็น `"polar":true`
5. เปิด Kindee ใน **Safari/Chrome** (ไม่ใช่ไอคอนบนหน้าจอโฮม เพราะตอน Polar ส่งกลับอาจไปเปิดคนละหน้าต่าง)
   → Fitness → Sleep → การ์ด Polar → **เชื่อมต่อ** หลังเชื่อมแล้วใช้จากไอคอนหน้าจอโฮมได้ตามปกติ

## ข้อควรรู้

- ชื่อฟิลด์ JSON ของ Polar ยังไม่เคยทดสอบกับบัญชีจริง ถ้าไม่ตรง การ์ดจะขึ้นคำเตือนพร้อมชื่อฟิลด์ที่ได้รับ และไม่บันทึกค่าใด
- ค่าที่กรอกเองไม่ถูกทับ Polar เติมเฉพาะช่องว่างและอัปเดตค่าที่ตัวเองเคยใส่
- ชีพจรจาก Polar เป็นค่าเฉลี่ยขณะหลับ เก็บแยกเป็น `nightHR` ไม่ใช้แทน Resting HR
