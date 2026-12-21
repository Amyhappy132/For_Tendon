# 科普媒体静态目录

视频与封面文件放在这里，通过 `/media/<文件名>` 访问，由 `HttpUtil.file()` 提供 MIME 与 HTTP Range（206 Partial Content）支持，供 Android `VideoView` 拖动进度。

- 视频：`.mp4`（H.264 + AAC，建议 720p，单文件 < 50MB）
- 封面：`.jpg` / `.png` / `.webp`

操作：把文件上传到本目录，然后在管理端「科普内容」里把 `mediaUrl` / `coverUrl` 填成 `/media/文件名`。
后期迁对象存储时，只需把这两个字段改成对象存储的 HTTPS URL，无需改客户端代码。

注意：本目录中的媒体文件属于运行数据，不建议把大文件提交进 Git；如需入库请控制体积。
