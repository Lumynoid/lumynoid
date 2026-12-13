# Lumynoid landing page notes

Catatan ini hanya backlog/rekomendasi; belum mengubah landing page atau aplikasi.

## Landing page

### Yang sudah kuat

- Hero punya headline yang jelas: `Your AI agent. In your pocket.`
- Living Flame memberi identitas visual yang khas dan interaktif.
- CTA utama sudah ada: Download APK dan GitHub.
- Preview desktop/mobile, pause, reduced-motion fallback, dan share look sudah dipikirkan.

### Yang masih kurang, berdasarkan prioritas

1. **Bukti produk nyata (P0)**
   - Flame menarik perhatian, tetapi belum menunjukkan pengalaman Lumynoid saat dipakai.
   - Tambahkan screenshot atau demo singkat chat, coding workspace, approval card, web search, Projects, dan scheduled task.

2. **Alasan memilih Lumynoid (P0)**
   - Jelaskan dalam satu blok singkat: BYOK, tanpa akun Lumynoid, tanpa langganan bot, endpoint milik pengguna, dan berjalan di Android.
   - Bedakan dengan chatbot biasa: agent dapat membaca/menulis file, menjalankan code, dan bekerja dari HP.

3. **Jalur download yang lebih meyakinkan (P0)**
   - CTA sebaiknya menyebut bahwa distribusi lewat APK GitHub/manual install.
   - Tampilkan versi terbaru, Android minimum, ABI/perangkat yang didukung, checksum/verifikasi, dan link release notes.

4. **Alur cerita halaman (P1)**
   - Setelah hero, tambahkan urutan: `What it does` → `How it works` → `Why it is private` → `Download`.
   - Saat ini halaman terasa lebih seperti playground/editor daripada landing page produk lengkap.

5. **Trust dan keamanan (P1)**
   - Tambahkan penjelasan singkat tentang API key, approval untuk aksi berisiko, workspace/project boundary, dan log aktivitas.
   - Hindari klaim keamanan absolut; jelaskan kontrol yang benar-benar tersedia.

6. **Use-case yang konkret (P1)**
   - Gunakan 3–4 contoh pendek, misalnya: `Fix a bug from your phone`, `Research with sources`, `Run a scheduled task`, `Preview the result offline`.
   - Setiap contoh sebaiknya dipasangkan dengan visual produk, bukan hanya copy.

7. **FAQ dan footer (P2)**
   - Jawab: apakah perlu akun, provider yang didukung, biaya, cara mendapatkan API key, Android minimum, dan cara update APK.
   - Tambahkan license, source repository, releases, privacy/security note, dan contact/report issue.

8. **Metadata share/search (P2)**
   - Tambahkan canonical URL, Open Graph image/title/description, Twitter card, dan favicon variants.
   - Pastikan preview link yang dibagikan menjual produknya, bukan hanya editor Living Flame.

### Arah desain

- Pertahankan Living Flame sebagai signature visual, tetapi jangan biarkan kontrol playground mengalahkan CTA produk.
- Pertahankan dark negative space, Geist, pink accent, dan fallback lokal.
- Jangan menambah ornamen sebelum product proof, privacy explanation, dan download trust selesai.

## Backlog aplikasi dari diskusi sebelumnya

1. Lampiran file/gambar di composer.
2. Aksi pesan: copy, edit/resend, retry/regenerate, share.
3. Search, pin, atau archive untuk percakapan.
4. Last run/status hasil pada layar jadwal.
5. Project memory dan goals yang persisten.
6. Trust center untuk akses file/network dan permission per project.
7. Onboarding provider/model yang lebih ramah pengguna awam.

## Prioritas keseluruhan

Untuk landing page: **product proof → value/privacy clarity → download trust**.

Untuk aplikasi: **attachments → message actions → conversation search/status**.
