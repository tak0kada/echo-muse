# Muse 向け端末コマンド

Muse は、端末が `link.register` の `commands_v2` で登録したコマンドを `link.invoke` で呼び出す。
本家のコマンドは `device.health` と `display.card` だけで、アラームの設定、照明の操作、端末の状態の読み取りはできない。
この文書では、追加したコマンドの構成、Echo Show 5 での設定手順、レビュー時の確認項目を説明する。

## 設計

- `device/DeviceCommands.kt` が `DeviceCommandModule` の一覧を持つ。機能を追加するときは、モジュールを1つ作り、一覧に1行足す。サービスは各モジュールの仕様を `commands_v2` に、案内文を `device.guide` にまとめる。コマンド名の重複は起動時に検出して失敗させる。
- コマンドはバックグラウンドで実行する。モジュールは `DeviceResult.ok(payload)` または `DeviceResult.error(code, message)` を返す。例外は呼び出し側で `internal_error` に変換する。
- コマンドの実行中にペアリングが変わることがある。モジュールは `CommandScope` を受け取り、操作の直前に毎回 `ensureValid()` を呼ぶ。ペアリングの解除後や再ペアリング後は処理を中断し、`unpaired` を返す。
- 全画面の表示は `NoticeActivity` に集約し、アラーム、メッセージ、撮影通知で共用する。アラーム音はアラーム用の音量で鳴らす。読み上げには Android の TTS を使い、日本語音声がなければ文字だけを表示する。読み上げ中はアラーム音を止め、終了や失敗の通知を受けたら再開する。
- 撮影は利用者が明示的に依頼したときだけ行う。通知画面が表示されたことを確認してからカメラを開き、撮影終了まで通知を維持する。通知が閉じられた場合やペアリングが解除された場合は撮影を中止し、一時ファイルを残さない。静止画は `Pictures/EchoMuse`、動画は `Movies/EchoMuse` に保存する。保存するのは最新の静止画20枚・動画5本までとし、古い撮影ファイルから自動で削除する。暗い静止画は標準の照度センサー（`Sensor.TYPE_LIGHT`）を短時間読み、部屋の暗さとシャッター閉の可能性を区別する。
- Muse が実行できる操作は意図的に絞る。シェル、ユーザー補助サービス、スマートロックの解錠、無音の撮影は提供しない。

## コマンド

以下の一覧には、後続の機能別 PR で追加する予定のコマンドを含む。共通基盤には個別コマンドは登録されていない。

| コマンド | 動作 | 制限 |
| --- | --- | --- |
| `alarm.set` | `HH:MM` にアラームを設定（`date`、`repeat`（none / daily / weekdays / weekends）、`label`、`message` は任意） | タイマーと合わせて30件まで。120秒鳴動。過去の日時は拒否 |
| `alarm.list` / `alarm.cancel` | 一覧、`id` または `all` による取り消し | |
| `timer.start` | `seconds` 秒のカウントダウン | 1〜86400秒 |
| `timer.list` / `timer.cancel` | 残り秒数つきの一覧、取り消し | |
| `display.message` | タイトルと本文を全画面で表示 | タイトル40文字、本文400文字、3〜600秒 |
| `screen.brightness` | 明るさの読み取り、`percent` による設定 | 約1%が下限。`WRITE_SETTINGS` が必要 |
| `audio.volume` | メディア音量とアラーム音量の読み取り、`percent` による設定 | |
| `device.status` | マイクのミュート、通話、画面、音量、周囲の照度の読み取り | 読み取り専用。Muse からミュートは解除できない |
| `camera.snapshot` | 640x480 以下の JPEG 1枚と平均輝度。既定で `Pictures/EchoMuse` に保存し、`save=false` で保存を省略 | 先にライブプレビュー付きの画面で通知し、3秒のカウントダウン後に撮影する。表示できなければ撮影しない。通知は撮影終了まで維持し、閉じられたら `notice_closed` で中止。シャッター音あり、連写なし。撮影後にも完了通知を出す。画像が暗い場合は照度センサーも読み、`dark_reason` を `shutter_closed`（室内が明るい）、`dark_room`（室内も暗い）、`unknown`（照度取得不可）のいずれかで返す。`likely_shutter_closed` は `shutter_closed` と `unknown` のとき true |
| `camera.clip` | 1〜10秒（既定5秒）の MP4 動画を `Movies/EchoMuse` に保存。録画直前のプレビュー画像を `thumbnail_jpeg_base64` で返す。音声は既定で含み、`include_audio=false` で無音にできる | 先にライブプレビュー付きの画面で通知し、プレビュー表示のまま3秒のカウントダウン後に録画する。表示できなければ録画しない。通知は録画終了まで維持し、閉じられたら中止。録画中は右上に赤い丸と `REC 残りN秒` を表示し、開始・停止音あり。プレビューと録画は同じ画角（フルクロップ・手ぶれ補正OFF）で切り替える。録画前にフレームと照度で確認し、`shutter_closed` なら録画せず中止。音声ありはハードウェアミュートで `mic_muted`、ビデオ通話中は Muse の音声を保留できないため `busy`。プレビューを表示できなければ `indicator_unavailable` で撮影しない。音声通話中はそのまま録画し、通話は切らない（通話との関係は「撮影の流れ」を参照）。録画中のペアリング解除で停止し、ファイルを残さない。最大10秒、20MB |
| `app.list` / `app.launch` | アプリ名またはパッケージ名でアプリを起動 | ランチャーに表示されるアプリの通常起動のみ |
| `media.control` | 再生、一時停止、再生と一時停止の切り替え、次、前、停止のメディアキー | |

SwitchBot と Nature Remo は直接実装せず、Home Assistant または外部ハブ経由の汎用コマンドとして別途追加を検討する。

アラームは `AlarmManager.setAlarmClock` で登録し、サービスの初期化時に登録し直す。
サービスは `BootReceiver` から起動するため、端末の再起動後も登録し直される。
アプリの停止中に過ぎた1回限りのアラームは、10分未満の遅れならすぐに鳴らし、それより古いものは破棄する。

## 端末の設定

1. デバッグ APK をビルドして導入する。これまでと同じデバッグ鍵で署名すれば、ペアリングと設定は残る。

   ```sh
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

2. バックグラウンドからの通知表示を許可する。

   ```sh
   adb shell appops set jp.nuits.echomuse SYSTEM_ALERT_WINDOW allow
   ```

3. 画面の明るさの変更を許可する。

   ```sh
   adb shell appops set jp.nuits.echomuse WRITE_SETTINGS allow
   ```

4. `camera.snapshot` / `camera.clip` を使う場合は、カメラを許可する。`camera.clip` の音声あり録画にはマイク権限（`RECORD_AUDIO`）も必要。

   ```sh
   adb shell pm grant jp.nuits.echomuse android.permission.CAMERA
   adb shell pm grant jp.nuits.echomuse android.permission.RECORD_AUDIO
   ```

5. この LineageOS では、物理シャッターを開けると Android のシステムカメラが自動起動する。Echo Muse からカメラを使う場合は、必要に応じてシステムカメラを無効化する（戻すときは `pm enable`）。

   ```sh
   adb shell pm disable-user --user 0 com.android.camera2
   # 戻す場合
   adb shell pm enable com.android.camera2
   ```

6. アプリを再起動する。次の `link.register` で、新しいコマンド一覧が Muse に届く。`adb shell am force-stop jp.nuits.echomuse` を実行してから起動し直す。

SwitchBot や Nature Remo は直接実装せず、Home Assistant または外部ハブ経由の設定を後続 PR で定義する。

## 撮影の流れ

`camera.snapshot` と `camera.clip` は同じ流れで動く。違うのは、カウントダウンの後に写真を1枚撮るか、動画を録るかだけである。

### ファイルの分担

| ファイル | 役割 |
|---|---|
| `CameraModule.kt` | コマンドの定義、引数と権限の確認、完了通知の文言 |
| `CaptureFlow.kt` | 写真と動画で共通の流れ。同時に1件だけ実行する、撮影画面と完了通知を出す、カウントダウン、効果音、音声通話の保留 |
| `PhotoCapture.kt` | 写真の撮影と、Muse に返す画像・明るさ・暗さの理由の作成（動画の事前確認でも使う） |
| `ClipCapture.kt` | 動画の録画。映像は `MediaRecorder`、音声は `ClipAudio.kt` |
| `ClipAudio.kt` | 動画の音声を `AudioRecord` で録って AAC にし、映像と1本の MP4 にまとめる |
| `CameraSession.kt` | Camera2 の開閉と撮影要求、撮影を続けてよいかの確認（`CaptureGuard`） |
| `CapturePreview.kt` | 撮影画面のプレビュー用 Surface の受け渡し |
| `CaptureStorage.kt` | MediaStore への保存と、古い撮影ファイルの削除 |
| `EchoMuseService.kt` | 音声通話の保留（`holdCallForCapture`）と、音声ループの一時停止（`suspendAudioForCapture`） |

### 音声通話中に撮影するとき

利用者から見た動きは次のとおり。

1. Muse が「撮りますね」などと話し、撮影コマンドを送る。
2. 端末は Muse が話し終えるのを待つ。画面が撮影画面に切り替わった時点で Muse はもう話しておらず、カウントダウンがすぐに始まる。
3. カウントダウン、撮影（動画なら録画）、完了通知が出ているあいだ、Muse は話さない。利用者の声も Muse に送らない。
4. 完了通知が閉じて Muse の画面に戻ると、Muse が撮影結果について話す。そのあとは普段どおりの会話に戻る。

```mermaid
sequenceDiagram
    participant M as Muse サーバー
    participant C as RealtimeVoiceCall
    participant S as EchoMuseService
    participant F as CaptureFlow
    participant N as NoticeActivity

    M->>F: camera.snapshot / camera.clip
    F->>S: holdCallForCapture()
    loop Muse の声が0.7秒途切れて返答も閉じるまで（最大6秒）
        S->>C: isPlayingVoice()
    end
    S->>C: setDeviceHold(true)
    Note over C: マイク送信を止める<br/>開いている返答を飛ばす<br/>無音タイムアウトを止める
    F->>N: 撮影画面（プレビュー）
    F->>N: カウントダウン 3, 2, 1
    Note over F: 写真を撮る / 動画を録る
    opt Muse が保留中に話し始めた場合
        M-->>C: 声と文字
        Note over C: 声は流さず、文字だけ Muse の画面に出す
    end
    F->>N: 完了通知（3〜4秒）
    N-->>F: 通知が閉じた
    F->>S: 保留を解く
    S->>C: setDeviceHold(false)
    F->>M: 撮影結果
    M->>C: 撮影結果へのコメント（普段どおり流れる）
```

保留を解いてから撮影結果を返す順番には意味がある。結果を返した時点で Muse はコメントを作り始めるので、保留中に返すとコメントが「保留中に始まった返答」になり、飛ばされてしまう。

### 決めたことと理由

- **撮影画面を出す前に、Muse が話し終えるのを待つ。** Muse は撮影コマンドを送ったあとも話し続けることがあり、撮影画面の上で話されると落ち着かない。話し終えたかどうかを直接知らせる信号はないので、声が0.7秒途切れ、かつ返答が閉じるのを待つ。返答の終了も見るのは、ネットワーク経由で届く声が話の途中でも途切れることがあるため。6秒待っても話し終えなければ、そのまま撮影に進む。
- **保留は、撮影画面を出す直前から完了通知が閉じるまで。** カウントダウンや完了通知の上で Muse が話すのも、録画中の音に Muse が返事をするのも、録画に Muse の声が入るのも避けたいので、利用者がカメラの画面を見ている間はずっと保留する。
- **保留中に届いた声は、ためずに飛ばす。** 保留中に開いていた返答と保留中に始まった返答は、声を最後まで流さない。文字は Muse の画面に出るので、内容は読める。声をためて後から流す方式も試したが、長い返答が途中で欠けることがあった。撮影中に Muse が話すことはまれなので、仕組みが単純な飛ばす方式にした。
- **保留中は利用者の声も送らない。** 保留は数秒から十数秒で、Muse もふだんから聞き逃すことがあるので、その間の声を捨てても会話は不自然にならないと判断した。録画中の声に Muse が返事をすることもなくなる。
- **保留中は無音タイムアウトを止める。** 撮影中に通話が切れないようにするため。
- **完了通知は通話中も出す。** 出さない場合も試したが、Muse の画面に戻ってからコメントが始まるまでの数秒（Muse がサムネイルを読んで返事を作る時間）が長く感じられた。完了通知が出ている間にその時間の一部が過ぎる。
- **通話は切らない。** 録画後に通話を自動でつなぎ直す仕組みは持たない。つなぎ直しても元の会話には戻らないため。Muse が動画を頼むときに通話を閉じないよう、guide とコマンド説明に「通話中にそのまま呼ぶ」と書いている。
- **ビデオ通話中の音声あり動画は `busy` で断る。** ビデオ通話では Muse の声を保留できないため。

### 音声ありの動画とマイク

Echo Muse は常に音声ループ（ウェイクワードの検出と通話のマイク入力）でマイクを読んでいる。音声ありの動画では、録画を始める直前に `suspendAudioForCapture` でこのループを止め、マイクを `ClipAudioRecorder` に渡す。録画が終わったら `resumeAudioAfterCapture` で再開する。呼び出しは入れ子にでき、最後の解放で再開する。

ループを止めている間は通話のマイク入力も止まるが、通話はその前から保留中なので、利用者の声はもともと送っていない。

## レビュー時の確認項目

- コマンド名は小文字のドット区切りで48バイト以内とし、型は `string, integer, number, boolean, object, array` のいずれかにする。説明文から、Muse がコマンドを使う場面を判断できる。
- すべての処理が入力を検証し、不正な入力には例外ではなくエラーを返す。
- トークンや署名をログや応答に含めない。
- 通信にはタイムアウトがあり、メインスレッドでは実行しない。画面の操作はメインスレッドに渡す。
- 端末の再起動後やアプリの更新後もアラームが残る。登録し直す処理は、サービスの初期化時に `DeviceCommands.onAppStart` から呼ばれる。
- 危険な操作を含まない。解錠、ランチャーにないアプリの起動、画面通知とシャッター音のない撮影はできない。動画は1回10秒までで、連続録画やバックグラウンドでの無通知録画をしない。
- 撮影中に通知を閉じた場合、ペアリング解除、カメラ切断、録画エラーが起きた場合は中止してエラーを返し、カメラとレコーダーを解放する。録画途中の切断を成功として返さない。
- 撮影ファイルは MediaStore の `Pictures/EchoMuse` / `Movies/EchoMuse` に保存し、一時ファイルを残さない。保存に失敗した場合はエラーを返す。
- マニフェストの変更は、各機能に必要なものだけにする。

## 実装上の注意（Echo Show 5）

- `NoticeActivity` は `singleTask` なので、表示中の通知（完了通知やアラームなど）に撮影通知が届くと同じ画面が使い回される。プレビューの有無が変わるときはレイアウトを作り直し、古いプレビューを解放する。
- 撮影画面は通知表示から撮影終了までプレビューを維持し、3秒カウントダウンと録画中の `REC 残りN秒` を重ねる。4:3 の映像は 960x480 に中央クロップして表示する。
- 写真はカウントダウン中はプレビューだけを流し、シャッター音の後に `ImageReader` へ `TEMPLATE_STILL_CAPTURE` の撮影要求を1回送る。撮影時にカメラを再オープンしない。保存するのはカメラの JPEG そのもの（縮小が必要なときだけ再符号化）で、Muse へ返す画像は応答を小さくするため品質70で再符号化する。
- 動画の録画リクエストは `TEMPLATE_RECORD` を使い、`SCALER_CROP_REGION` をセンサー全面、`CONTROL_VIDEO_STABILIZATION_MODE` を OFF にして画角の拡大を防ぐ。
- 動画はカメラを1回だけ開く。セッションには最初から録画先とプレビューの両方を構成し、カウントダウンと事前確認の間はプレビューだけを流す。`MediaRecorder.start()` の後に録画先を含む repeating request に切り替えるので、録画開始で画角が変わらない。
- `MediaRecorder` は映像だけを録る。Echo Show 5（第2世代）の音声 HAL は、開いたばかりの入力で数秒〜数分過去のキャプチャ時刻を返すことがある。`MediaRecorder` の AudioSource は開始時刻より前の時刻が付いたバッファを捨てるため、音声トラックが0フレームになり `MediaRecorder.stop()` が `-1007` で失敗する（成功するかどうかは、最初のバッファで時刻取得がたまたま失敗するかどうかで決まっていた。Muse 経由か adb 直接かとは無関係）。音声は `AudioRecord`（`VOICE_RECOGNITION`、48kHz モノラル）で読み、サンプル数から時刻を付けて `MediaCodec` で AAC 128kbps に符号化し、録画終了後に `MediaMuxer` で映像と1本の MP4 にまとめる。音声の0秒はカメラが録画先へ出力を始めた時点で、映像の終わりより後の音声は切り捨てる。
- この端末では `adb shell dumpsys media.audio_flinger` が音声 HAL（`android.hardware.audio.service`）をクラッシュさせ、再起動させる。録画の調査には使わない。
- 音声通話との関係と、音声ありの録画でマイクを渡す仕組みは「撮影の流れ」に書いた。
- 検証用の一時レシーバーやデバッグコードは、確認後に削除してからビルドし直す。
