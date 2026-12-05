# Quest 3 の Termux ブラウザによる YouTube 再生

2026年11月29日から12月5日までの実機記録。上限32、64、512や音量の値は各観測時点のもの。再起動後はその時点の値を読み直す。現在の開発手順は[Quest 開発プレフライト](../../development/quest-development-preflight.md)、音声の設定は[利用ガイド](../../guides/usage.md)を参照する。

2026年11月29日（Quest の現地時刻）に Eidolon Build 182 で実施。Firefox 161.0 と Chromium 158.0.8127.88 の標準プロファイルに YouTube の選択画質 480p を保存した。両方ともブラウザをいったん終了し、次の起動で保存値、実解像度 854×480、再生時刻とフレーム数の増加を確認した。Chromium は YouTube の画質メニューを使った。Firefox はメニュー操作だけでは保持されなかったため、同じ YouTube オリジンの画質設定を保存し、別の起動で読み戻した。動画ごとの配信条件で実解像度は変わりうる。

## 実窓での比較

[Blender Foundation の Big Buck Bunny](https://www.youtube.com/watch?v=aqz-KE-bpKQ) を Quest 内から実際にストリーミングした。各ブラウザを単独で起動し、Eidolon の窓の表示と XR のフォーカスを確認。ブラウザ内の動画表示を 640×360 CSS ピクセルに揃え、同じ動画の開始後約33〜35秒から約22秒を測定した。動画は AV1、音声ストリームは同一。720p では約60 fps、480p では約30 fps が配信された。各行は表示寸法、実解像度、動画の識別子、前景、再生の継続が揃った1回の結果。

| ブラウザ | 実際の配信 | ブラウザ CPU | Waypipe CPU | 合計 CPU | 報告されたコマ落ち |
| --- | --- | ---: | ---: | ---: | ---: |
| Chromium | 480p / 30 fps | 76.6% | 95.1% | 171.7% | 40 / 660（6.1%） |
| Firefox | 480p / 30 fps | 103.7% | 47.2% | 150.9% | 607 / 663（91.6%） |
| Chromium | 720p / 60 fps | 122.5% | 43.7% | 166.2% | 407 / 1369（29.7%） |
| Firefox | 720p / 60 fps | 98.4% | 94.0% | 192.4% | 1280 / 1347（95.0%） |

CPU は対象プロセスのユーザー時間とシステム時間の増加を実時間で割った値で、100% は1コア相当。ブラウザとその子、および Termux の Waypipe を集計した。Android 全体の消費電力は測定していない。コマ落ちは動画要素の getVideoPlaybackQuality() で区間の差分を得た。表示を継続して再生できた条件で比較し、途中でスリープした試行、バックグラウンドになった試行、再生エラーとなった試行は表から除いた。

今回の窓サイズでは自動選択も当初 480p だった。480p を選ぶと、720p60 に上げた場合より Chromium のブラウザ処理が少なく、再生できたフレームの割合が高かった。Waypipe を含めた合計では 480p の Firefox が低かったが、Firefox で表示できたフレームは少なかった。Firefox の隔離プロファイルで AV1 を無効にして VP9 の 480p30 を再生してもコマ落ちは 601 / 659。通常プロファイルの対応コーデックは維持した。360p と Firefox の描画タイミング変更は安定した比較値を得られなかった。

## GPU、バッテリー、プロセス上限

- Termux の UID から Android の EGL/GLES で Adreno 740 上に描画し、RGBA が期待値（64, 128, 191, 255）と一致した。通常の Chromium が報告した描画経路は llvmpipe、動画デコードはソフトウェア、対応ハードウェア動画プロファイル数は0。隔離した Turnip ドライバーで Zink と ANGLE/Vulkan を試すとデバイス作成時に VK_ERROR_OUT_OF_DEVICE_MEMORY となり、WebGL コンテキストも作成できなかった。Android のベンダー Vulkan ローダーを使う別試行でもブラウザによる成功確認には至らなかった。
- Android の MediaCodec を Termux から直接使い、Qualcomm の H.264 デコーダーで1フレーム、VP9 デコーダーで3フレームの画素データを取り出した。配布版 Chromium のビルドには use_vaapi=false が指定されている。[Termux の Chromium ビルド](https://github.com/termux/termux-packages/blob/master/x11-packages/chromium/build.sh)
- Termux の一時 D-Bus で ListNames が応答した。Termux 用 UPower には termux-battery-status で Android の電池情報を取得してセッションバスで公開する実装がある。デバイスの Termux:API アプリ、CLI、UPower は調査時に未導入で、Chromium への電池情報配信は未検証。Chromium 向けにはバスの接続先を UPower に揃える必要がある。[Termux 用 UPower の実装](https://github.com/termux/termux-packages/tree/master/packages/upower)
- OS の DeviceConfig の保存値と ActivityManager の有効値は32で一致し、ADB シェルの WRITE_DEVICE_CONFIG 権限も確認した。これは端末全体で追跡される子プロセスの上限。Android は再び Termux の SSH セッションを Trimming phantom processes で終了した。[Android 14 の設定実装](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-14.0.0_r1/services/core/java/com/android/server/am/ActivityManagerConstants.java)
- 本体スピーカーのメディア音量を 5/15 から 3/15 に変更した。ADB の標準音量コマンドと Meta CLI は書き込み成功相当の表示でも実際には5のままだった。AudioService が呼び出し元のパッケージ名と UID の不一致を記録していた。正しいシェルのパッケージコンテキストから AudioManager を呼ぶと設定が反映され、Android と Meta CLI の双方で3を確認した。

## 11月29日の試験終了時の状態

試験専用のブラウザプロセスの残存が0であることを確認し、隔離したプロファイルと一時ドライバーを片付けた。通常のランチャーから Chromium を開き直し、Wayland モードの Chromium 1プロセス（ブラウザ本体）と表示中の窓2枚を確認した。終了時の本体メディア音量は3、子プロセス上限は32。開発中に失効した近接センサーの一時設定を30分更新した。

## 2026-12-04 のターミナル終了

Build 219 で Chromium の YouTube 再生中にターミナルが消えた。23:45:13 JST に ActivityManager が Termux の `sshd` と SSH セッションなどを `Trimming phantom processes` で終了した。同時刻に `foot` が Wayland ソケットのエラーと端末のハングアップを記録し、Eidolon の窓が閉じた。Termux 本体は同じ PID で稼働し、フォアグラウンドサービスも継続していた。

再発時は `adb -s "$quest_serial" shell dumpsys activity exit-info com.termux` と、`logcat` の `am_kill`、`ActivityManager`、`foot` を時刻で照合する。Termux 本体の終了履歴だけでは子プロセスの終了を捉えられない。端末全体の有効上限は `dumpsys activity settings` の `max_phantom_processes` で確認でき、今回は32だった。`dumpsys activity processes` では稼働中の `foot` と Chromium を同じ Termux 本体に紐づく子プロセスとして確認した。

Android 14 の標準実装は親アプリプロセスの OOM 優先度順に残し、同順位では Android がより最近認識した子プロセスを優先して残す。Chromium の起動でプロセス数が増え、既存の SSH 経路が整理されたという見方と今回のログは整合する。終了直前の全プロセスの順位は未取得。端末設定の変更は行っていない。[Android 14 の子プロセス整理の実装](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/services/core/java/com/android/server/am/PhantomProcessList.java#L396-L435)

## 開発用 Quest で子プロセスの上限を64に変更した手順

`activity_manager.max_phantom_processes` は、端末全体で ActivityManager が追跡する子プロセス数の上限。照合済みの ADB 接続先を `quest_serial` に指定し、接続を管理する Ubuntu Desktop から実行する。

```sh
# 1. 保存値と有効値を記録する
adb -s "$quest_serial" shell device_config get activity_manager max_phantom_processes
adb -s "$quest_serial" shell dumpsys activity settings | grep -F max_phantom_processes

# 2. 上限を64に設定する
adb -s "$quest_serial" shell device_config put activity_manager max_phantom_processes 64

# 3. 保存値が64、有効値が max_phantom_processes=64 になったことを確認する
adb -s "$quest_serial" shell device_config get activity_manager max_phantom_processes
adb -s "$quest_serial" shell dumpsys activity settings | grep -F max_phantom_processes
```

ActivityManager は実行中に値を読み直す。復元時は手順2で元の保存値を指定し、手順3で確認する。元の保存値が `null` だった場合は `adb -s "$quest_serial" shell device_config delete activity_manager max_phantom_processes` で既定値に戻す。上限を下げた時点で追跡中の子プロセス数が上限を超えていると、超過分が終了することがある。[Android 14 の上限更新処理](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/services/core/java/com/android/server/am/ActivityManagerConstants.java#L1781-L1789)

2026-12-05 00:11 JST、Build 219 の開発用 Quest 3 で、保存値と有効値がともに32であることを確認してから64に変更した。書き込み直後と17秒後の再確認で、両方とも64だった。この試行では実機確認用に64を維持し、変更前の値として32を記録した。64での YouTube 再生による再現確認と再起動後の値は未確認。

## 2026-12-05 の音声経路の確認

2026-11-28 23:56 JST に、ランチャーから起動した Termux 版 Chromium で YouTube の音声を利用者が聴取した。当時の経路は Chromium → PipeWire の PulseAudio 互換サーバー → PulseAudio の OpenSL ES 出力 → Quest のスピーカー。聴取直後の記録でも Chromium の再生ストリームと Android 出力の稼働を確認した。[Termux 版 Chromium のビルド設定](https://github.com/termux/termux-packages/blob/master/x11-packages/chromium/build.sh)

Build 219 の 00:15 JST の読み取りでは音声サービスと両方の出力先が応答し、Chromium の再生ストリームは0件だった。出力先は本体スピーカーで、Android の `STREAM_MUSIC` は 0/15。次に無音を調べる際は `dumpsys audio` の現在の出力先とメディア音量を確かめ、再生中に Chromium のストリームと Android 出力の稼働を照合する。今回の読み取りでは音量の変更や再生試験を行っていない。

同日09:21 JST の Build 221 では、本体スピーカーのメディア音量が7/15で、Chromium は稼働中だった。Termux の PulseAudio、PipeWire、pipewire-pulse、WirePlumber が止まっており、残存していた Unix ソケットは接続を拒否した。稼働中のサービスがないことを確認して残存ソケットを除き、既存の設定で音声サービスを起動した。無音データの試験で PipeWire と Android 側の出力がともに稼働した。続く再生中の観測で、Chromium の再生ストリーム1件と Android 側の出力の稼働を確認した。再起動後の自動起動設定は未導入。

09:29 JST の再確認でも Chromium の再生ストリーム1件と両側の出力が稼働中だった。Termux の `termux-services` には `eidolon-sshd` が登録済みで、音声サービスの登録はなかった。Termux 起動時に音声を立ち上げる候補は、既存の runit で PulseAudio → PipeWire／PipeWire-Pulse の順に管理する方法。音声デーモンは稼働中でも ActivityManager の子プロセス一覧に出なかった。HUD では Android のメディア音量を読み、音声サービスの状態は Termux 側でソケットと出力先の応答を確認した結果を使う。CAVA は端末のパッケージ索引にあり、出力音を取得する入力元は `eidolon_quest.monitor` と確認した。音声サービス登録、HUD の追加、CAVA の導入は未実施。

同日の Build 222 で、Termux の `eidolon-audio` を runit の有効なサービスとして登録した。Termux の `pipewire` パッケージには `pipewire-pulse` と `wireplumber` の実行ファイルが含まれていた。Eidolon の HUD でメディア音量 5 / 15 と、試験音声ストリームによる `待機 → 再生中 → 待機` を確認した。CAVA 1.0.0 は `eidolon_quest.monitor` の入力で周波数データを出力し、Eidolon のアプリ一覧から専用の Termux ウィンドウとして起動した。再導入手順は[利用ガイドの「Termux の音声と CAVA」](../../guides/usage.md#termux-の音声と-cava)を参照する。Quest 全体を再起動する試験は行っていない。

## 2026-12-05 の再起動後の確認

00:34 JST に、再起動した同じ開発用 Quest 3 を Ubuntu Desktop の USB ADB で照合した。Wi-Fi ADB の待受を再有効化し、Wi-Fi 側も同じ端末・同じ起動であることを確認した。上限の保存値と有効値は両方32に戻っていたため、開発設定の引き継ぎに沿って Wi-Fi ADB から64を再適用し、00:35 JST に両方64と確認した。

実機では ADB シェルに `WRITE_DEVICE_CONFIG` があり、通常インストールした Eidolon APK にはなかった。Android 14 は書き込み元に保護された権限を要求する。開発ツールから変更する場合は、照合済み Quest に対して権限を持つ ADB シェルで実行する。[Android 14 の権限定義](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/core/res/AndroidManifest.xml#L3703-L3710) · [書き込み元の照合](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/packages/SettingsProvider/src/com/android/providers/settings/SettingsProvider.java#L2105-L2136)

## 2026-12-05 00:46 の Chromium 終了

Build 219 で子プロセス上限を64に設定したあとの観測。00:46:37.984 JST から Waypipe の子プロセスが終了し、`foot` が Wayland の接続エラーを記録した。続いて SSH セッションが終了コード255で終了し、Chromium の複数プロセスに `SIGHUP` が記録された。Eidolon は Chromium とターミナルの窓を閉じた。終了後も Termux 本体、Eidolon、および Termux のフォアグラウンドサービスは稼働し、上限の有効値は64だった。

00:45:44 には別の PID の `sshd-session` に対する `Trimming phantom processes` があり、00:46:16 には Android の低メモリ処理が他のプロセスを終了していた。Chromium の終了時刻に対応する直接の低メモリ終了や標準プロファイルの新規クラッシュダンプは確認できなかった。SSH と Waypipe の接続が最初に切れた理由は未確定。

## 2026-12-05 00:53 の上限512の試行

同じ開発用 Quest 3 で、両方の値が64であることを確認してから `device_config put activity_manager max_phantom_processes 512` を実行した。保存値と ActivityManager の有効値は両方512。今回の試行の復元値は64。512での YouTube 再生と再起動後の保持は未確認。

## 2026-12-05 の HUD 向け読み取り調査

Build 219 の Quest 3 で、ADB シェルの `dumpsys activity settings` から有効上限512を取得した。`dumpsys activity processes` の `All Active App Child Processes` に追跡中の子プロセスが22件あり、HUD 表示なら `22 / 512` に相当する。分子には、この区画の稼働中の記録を数える。

インストール済み Eidolon の UID で同じ照会を試すと、ActivityManager は `DUMP` 権限がないため拒否した。通常 APK から `activity_manager` の DeviceConfig を直接読む経路も保護されている。開発版に限って `DUMP` を付与する案と、開発ホストで取得した件数・上限を HUD に渡す案がある。開発版への権限付与と HUD 実装は未実施。[Android 14 の DUMP 権限定義](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/core/res/AndroidManifest.xml#L3979-L3982)

### 開発版 Build 220 での検証

同じ Quest 3 に Build 220 を Wi-Fi ADB で上書きし、APK のハッシュを照合した。`DUMP` だけを付与した時点では、ActivityManager が `PACKAGE_USAGE_STATS` の不足を返した。Eidolon の「使用状況へのアクセス」が許可済みであることを確認し、開発用に同権限を追加付与すると、Eidolon の UID から 11件 / 有効上限512を取得できた。XR が `FOCUSED` のときに HUD コンポーネントが同じ値を受け取ったことをログで確認した。開発版のマージ済みマニフェストだけに `DUMP` があり、JVM 619件、Android lint、APK 同梱検証が成功した。

### 開発版 Build 221 での HUD の高さ修正

Build 220 の装着確認と撮影では「OS熱」まで表示され、子プロセスの行が見切れていた。SDK の既定値は500 dp/mで、従来の高さ .46 m に標準 HUD の10行が収まる。子プロセス表示が有効な開発版の高さを .58 m に変更した。Build 221 を上書きして APK を照合し、XR `FOCUSED` と HUD の読み取り 11 / 32 を記録した。修正版の撮影では HUD 下端まで確認できず、装着時の視認確認が残っている。
