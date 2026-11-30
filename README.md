# 卡拉OK（StemKaraoke）

用自己的歌唱 KTV：分出人聲和伴奏，原唱／伴唱一鍵切換，畫面放字幕和背景影片，可以直接看手機，也可以接電視。

和 [StemDJ](https://github.com/znikang/ai-stemdj) 共用播放引擎（C++ Core：播放、Keylock、拍點），但是獨立的 App。

## 現在的進度

- [x] Android 骨架：Kotlin + Compose，Oboe 播放（StemDJ 的引擎）
- [x] 手機音樂：直接列出手機裡的歌（系統媒體庫的歌名、歌手），多選加入；舊歌自動補上歌名資訊
- [x] 曲庫：一次加入好幾首，加進來就排隊分離人聲（「分離」分頁看進度、可停止）；搜尋歌名、點歌、插播、刪除
- [x] 歌單：點歌、上移、移除、下一首；唱完自動接下一首；每首記住 Key 和導唱音量
- [x] 版面：手機直式（上面畫面、下面控制）；橫式和折疊機打開時全螢幕畫面，點一下叫出控制
- [x] 分人聲／伴奏（手機上 htdemucs，ONNX CPU）：點歌後先放原曲，背景分離，分好自動換成兩軌、接著唱
- [x] 原唱／伴唱切換（淡入淡出）、導唱音量、升降 Key ±6（每首記住）、速度 80–120%（不變調）
- [x] 耳機／藍牙遙控：播放暫停；下一首鍵 = 原唱／伴唱；上一首鍵 = 從頭
- [x] NPU 加速（設定 → 測試 NPU；分離在獨立程序，NPU 出錯不影響播放，會自動改用 CPU）
- [ ] Mac 分離
- [x] KTV 字幕：上下兩行交替（上靠左、下靠右）、逐字變色、開唱前倒數點、前奏／間奏顯示（依人聲軌判斷哪句唱完）；字大加黑框；設定裡可調字幕大小（小／中／大／特大）和顏色（粉紅、天藍、金黃、翠綠、經典）
- [x] 歌詞：加入曲庫就先用 LRCLIB 抓逐行歌詞；分好人聲後 Whisper 聽人聲逐字對時間（找不到歌詞就用聽寫的）；第一次會下載 Whisper 模型（約 550 MB）
- [x] 沒有標籤的檔（YouTube 轉 MP3）：從檔名整理出歌手和歌名（去掉 Official MV、【】宣傳字等）再搜歌詞
- [x] 歌詞畫面：手動搜尋（LRCLIB）、挑版本；校時：早／晚 0.5 秒、點一行跳過去、長按一行＝這行從現在開始
- [x] 背景（即時畫，不用算圖）：貓咪剪影（黃昏的牆上，黑貓一步一步走過去、腳和尾巴會動，一隻貓坐著甩尾巴）；小動物（Noto Emoji 的貓、狗、兔子、小鴨等，白天草地上一蹦一蹦走過去；圖片 Apache 2.0，見 third_party/noto-emoji）、漸層流動、粒子、星空；每首可指定，也可設預設
- [ ] 頻譜、相簿背景；接電視

## 麥克風

人聲**不經過手機**：麥克風接混音器或 KTV 音箱，App 只放伴奏，所以 App 不要求麥克風權限。

## Build

```
./build_local.sh            # app/build/outputs/apk/debug/app-debug.apk
./build_local.sh --install  # 裝到用 USB 接著的手機
```

需要 Android SDK（預設 `~/Library/Android/sdk`）和 JDK 17 或 21。第一次會從 StemDJ 的 release 下載分離模型（htdemucs，約 175 MB）放進 APK。

## 共用的程式

`Core/`（含 OnnxBackend、demucs_onnx）、`app/src/main/cpp/AudioPlayer.*`、`whisper_jni.cpp`，和 `AudioDecoder.kt`、`Lyrics.kt`、`LyricsAligner.kt`、`PhoneLyrics.kt` 是從 StemDJ 複製來的，不要在這裡改：在 ai-stemdj 改好後執行

```
scripts/sync_core.sh ../ai-stemdj
```

`Core/SYNCED_FROM` 記錄是從哪個 commit 複製的。
