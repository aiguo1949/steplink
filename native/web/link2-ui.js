/* 由 link2/sync-ui.py 从 link2/ui.json 生成，不要手改 */
window.LINK2_UI = {
  "version": 3,
  "image": {
    "pcMaxW": 150,
    "pcMaxH": 220,
    "pcMinH": 60,
    "phoneMaxW": 120,
    "phoneMaxH": 180,
    "phoneMinH": 56
  },
  "size": {
    "units": [
      {
        "limit": 1024,
        "suffix": "B",
        "div": 1,
        "dec": 0
      },
      {
        "limit": 1048576,
        "suffix": "KB",
        "div": 1024,
        "dec": 0
      },
      {
        "limit": 1073741824,
        "suffix": "MB",
        "div": 1048576,
        "dec": 1
      },
      {
        "limit": 0,
        "suffix": "GB",
        "div": 1073741824,
        "dec": 2
      }
    ],
    "sep": " ",
    "emptyWhenZero": true
  },
  "icons": [
    {
      "ext": [
        "xlsx",
        "xls",
        "csv"
      ],
      "icon": "📊"
    },
    {
      "ext": [
        "pptx",
        "ppt"
      ],
      "icon": "📑"
    },
    {
      "ext": [
        "docx",
        "doc",
        "rtf",
        "txt",
        "md"
      ],
      "icon": "📄"
    },
    {
      "ext": [
        "pdf"
      ],
      "icon": "📕"
    },
    {
      "ext": [
        "zip",
        "rar",
        "7z",
        "gz",
        "tar"
      ],
      "icon": "🗜"
    },
    {
      "ext": [
        "apk"
      ],
      "icon": "📦"
    },
    {
      "ext": [
        "mp4",
        "mov",
        "avi",
        "mkv"
      ],
      "icon": "🎬"
    },
    {
      "ext": [
        "mp3",
        "wav",
        "flac",
        "m4a"
      ],
      "icon": "🎵"
    }
  ],
  "fallbackIcon": "📎",
  "imageExt": [
    "png",
    "jpg",
    "jpeg",
    "gif",
    "webp",
    "bmp",
    "heic",
    "heif",
    "avif",
    "tif",
    "tiff"
  ],
  "mime": {
    "jpg": "image/jpeg",
    "jpeg": "image/jpeg",
    "png": "image/png",
    "gif": "image/gif",
    "webp": "image/webp",
    "pdf": "application/pdf",
    "txt": "text/plain; charset=utf-8",
    "md": "text/plain; charset=utf-8",
    "mp4": "video/mp4",
    "mp3": "audio/mpeg",
    "apk": "application/vnd.android.package-archive"
  },
  "fallbackMime": "application/octet-stream"
};
