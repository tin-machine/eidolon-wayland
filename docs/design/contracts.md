---
id: initial-phases-contracts
title: Initial phases shared protocol and lifecycle contracts
type: contract
design_status: proposed
feature: initial-phases
created: "2026-11-04"
last_reviewed: "2026-11-13"
baseline_commit: "443d5f740053efc0c55914ed4c556118e54d4220"
depends_on: []
related_sources:
  - native/model/src/commands.rs
  - native/core/src/runtime.rs
---
# 共通契約 v1

本書の型・関数・event名は**これから実装するEidolon独自API**。SDK/crateのAPIは[sources.md](sources.md)で区別する。数値上限は初期の設計値で、測定値ではない。

## ファイルと依存方向

```text
rust-toolchain.toml                  # 1.95.0、rustfmt/clippy、aarch64 Android
Cargo.toml / Cargo.lock              # workspace、default-membersはmodel
native/model/src/                   # Android/GL/Tokioを依存に持たない
  ids.rs state.rs commands.rs input.rs layout.rs limits.rs
native/core/src/                    # protocol/model owner、統合supervisor
  runtime.rs session.rs diagnostics.rs
  compositor/{mod,protocol,shm,snapshot}.rs
  helper.rs
native/render/src/                  # Android EGL/GL owner、入力は所有済みsnapshot
  surface.rs egl.rs pattern.rs compositor.rs
native/transport/src/               # russh/Tokio、UIとWaylandには依存しない
  session.rs host_key.rs exec.rs forward.rs launcher.rs
native/android/src/                 # cdylib libeidolon_native.so、JNI/Keystore adapter
  lib.rs registry.rs bridge.rs build_info.rs
native/fixtures/                    # helper probe、SHM client。debug専用
android/app/src/main/java/io/github/tinmachine/eidolon/
  NativeBridge.kt NativeSessionHost.kt SpatialPanelAdapter.kt
  InputAdapter.kt CredentialStore.kt DiagnosticsStore.kt
```

`model`←`core`、`model`←`render`、`model`←`transport`、`core`→`render`/`transport`（ownerの停止とcredential slot）、`android`→各crate。循環依存禁止。Android専用依存は`cfg(target_os = "android")`で囲み、host model testをSDKなしで実行する。必要になるtaskまで空のcrateを大量に追加しない。

## 識別子と所有者

| 値 | 所有・発行 | 規則 |
| --- | --- | --- |
| RuntimeHandle | JNI registry | 正のsigned 64 bit。pointerを公開しない。process内で再利用しない |
| SessionId | Rust I/O supervisor | 正のsigned 64 bit単調増加。新しい製品接続の開始前にjournalへ採番を保存し、runtime再生成・process再起動でも過去IDを再利用しない |
| WindowId / SurfaceId | protocol owner | session内単調増加。Wayland object IDやSDK Entity IDと同一視しない |
| SceneEpoch | Kotlin NativeSessionHost | SDK scene再生成ごとに増加 |
| SurfaceGeneration | Kotlin panel binding | window/scene内で新しいSurfaceごとに増加 |
| FrameSeq / CommandSeq | 各発行owner | 同一識別子内単調増加 |
| RemoteNonce | transport | ランダム16桁小文字hex、exclusive directory作成。認証鍵の代わりには使わない |

render targetは`(session, window, scene, generation)`、frame内の画像は`(session, surface, content_seq)`。古いtupleへの入力・attach/detach・ack・frameは`STALE`として無害に破棄する。JSONのIDは十進文字列にし、Kotlin/JavaScriptの浮動小数点変換による桁落ちを避ける。JNI引数のIDは`Long`、Rustでは範囲検査して整数型へ変換する。

## 四つの実行領域

| 領域 | 持つもの | してはいけないこと |
| --- | --- | --- |
| Kotlin SDK/UI | Activity、Entity、入力listener、SDK所有Surface、適用結果 | GL、SSH待ち、thread join、framebuffer copy |
| Rust protocol/model owner | Smithay、WindowManager、SHM保護下copy、Wayland FD、snapshot、supervisor状態 | EGL present、ネットワークのblocking wait |
| Rust GL owner | NativeWindow参照、EGL、GlesRenderer、texture | Smithay protocol object/JNI local refの保管 |
| Tokio runtime | russh、bridge、remote lease、child I/O | GL、modelの直接書換え |

MVPではTokio worker 2、protocol 1、GL 1。T02のI/O supervisor thread一件が接続ごとのTokio runtimeを所有し、blocking poolは最大一件。終了時のruntime dropをsupervisor上で行い、旧task/FD/worker回収後だけ次の接続を許す。`transport.workers`はsupervisor、`tokio_threads`はworker/blocking threadの実数を別に記録する。UIからのcallはenqueueと短い検証まで。GL ownerは作成threadで最後まで保持し、`unsafe impl Send/Sync`で制約を消さない。

SHMはprotocol ownerが保護されたcallback内で所有済みbyte列へcopyし、Rustの`Arc`等でimmutable snapshotをGLへ渡す。共有pointer、`WlBuffer`、EGL objectはqueueに入れない。詳細は[SHM契約](phase-3.md#shm)。

## JNI入口

`NativeBridge`はKotlin `object`と`@JvmStatic external`で固定する。次のsignatureをB01/B03で導入し、実装前の全native宣言を一度に呼ばない。

```kotlin
external fun nativeBuildInfo(): String
external fun nativeCreate(configJson: String): Long
external fun nativeCommand(handle: Long, commandJson: String): Int
external fun nativeAttachSurface(
    handle: Long, session: Long, window: Long, scene: Long, generation: Long,
    surface: android.view.Surface, widthPx: Int, heightPx: Int
): Int
external fun nativeAttachWindowSurface(
    handle: Long, session: Long, window: Long, scene: Long, generation: Long,
    surface: android.view.Surface, widthPx: Int, heightPx: Int
): Int
external fun nativePoll(handle: Long, maxEvents: Int): String
external fun nativeSnapshot(handle: Long): String
external fun nativeImeUi(handle: Long): String
external fun nativeRequestStop(handle: Long): Int
external fun nativeDestroy(handle: Long): Int
```

- `nativeCreate`はconfig検査後にregistryへ登録しthreadを起動、handleを返す。初期化完了は別event。失敗時は例外と0、半端なhandleを残さない。
- `nativeCommand`はschema v1の小さいJSON。command全体16 KiB、未知field/tag、無効ID、NaN/Infinity、過大寸法を拒否する。
- `nativeAttachSurface`内で`ANativeWindow`参照を取得する。enqueue失敗時はその参照を直ちに解放する。Java local refとJNI環境を保存しない。
- `nativePoll`は1回最大64件/64 KiB。runtime が通知した変更をまとめて worker で読む。poll 自体は待機せず、残りがあれば再通知する。ホストと SDK パネルは独立して現在状態を照合し、通常は約1秒ごとにも再確認する。入力・解放など期限の短い進行中の操作には短い確認周期を使える。
- `nativeRequestStop`はatomic停止flagを立てて戻る。`nativeDestroy`はStopped後のregistry回収、停止中はBUSY。二重destroyは安全な結果を返す。
- 初期化を含む各入口は`jni 0.22.4`の`EnvUnowned`→`with_env`とErrorPolicyを使う。panicをFFI境界の外へunwindさせない。通常の失敗は安定code、unexpected panicはruntimeをFailedへ移し再利用しない。

戻り値: `0 ACCEPTED`、`1 STALE`、`2 BUSY`、`3 INVALID_ARGUMENT`、`4 NOT_READY`、`5 FAILED`。ACCEPTEDはenqueue成功であって処理完了ではない。完了eventに同じ`request_id`を入れる。実装後はKotlin定数とRust enumが一致する契約testを持つ。

command envelope:

```json
{"schema":1,"request_id":"17","type":"resize_logical","target":{"session":"1","window":"2","scene":"1","generation":"1"},"width":1024,"height":768}
```

主要tag: `connect`、`disconnect`、`reset_input`、`set_xr_state`、`scene_ready`、`surface_lost`、`resize_logical`、`set_pose`、`set_physical_size`、`set_background`、`close_window`、`pointer`、`key`。`connect`は登録済みprofile IDだけを指定し、任意shell commandや秘密鍵本文を受け取らない。

I03で`cancel_connect(connect_request)`を追加した。元の`connect.request_id`と一致する進行中の接続だけを取り消す。
両IDは正のi64を表す文字列で、SessionId割当前も有効。古いrequestはSTALEとなり、再接続やその入力を解除しない。
通常の`disconnect(session)`も維持する。どちらも受付と完了eventを区別し、取消完了後のowner回収はtransport snapshotで確認する。
入力commandは全target tupleと`input_epoch`を持ち、keyはさらに`focus_token`を必須とする。
tokenはkeyboard focus変更ごとに更新し、同じwindowへの再入でも古いkeyを拒否する。
pointer capture中のkeyboard focus変更はepochを進めず、同じpressのreleaseを失わない。

NX09の限定試作では`ime(target, transaction)`を追加した。SDK targetの全世代と、transactionの
session/window/surface/focus_token/input_epoch/activation/edit_revisionを照合する。
`nativeImeUi`はsurroundingを含み得るUI専用の所有済みsnapshotで、通常診断・poll・ログへ保存しない。
backendは既定off。現段階の`set_ime_backend(session, enabled)`による有効化はdebugのみとし、
A1/A2受入れ前の通常機能とはしない。reset・非表示・停止ではUI snapshotを失効させる。
enqueueのACCEPTEDとcommand_completeの配送完了を区別し、拒否された確定を再送しない。
text-inputのwire serialと編集内容の世代は別に扱う。geometry-only更新ではrevisionを保ち、
同revisionの既知serial区間だけを受理し、最新serialでdoneを送る。本文を新しいtargetへ付け替えない。
詳細と検証範囲は[IME実装記録](../features/android-ime/android-ime-implementation-20261107.md)を参照する。

I06では`set_pose(target,pose)`、`pose_applied(target,pose_command?,pose)`、
`set_background(background)`、`background_applied(scene,background_command?,background)`、
`set_keyboard_layout(layout)`を追加した。poseのJSON回転は`rotation_xyzw`。
希望値と適用ackを分け、新scene/Surfaceの古いackを拒否する。配置編集・配列切替は入力を解除する。
`preferences_dir`へnoBackupFilesDirを渡し、schema付き最大64KiBを原子的に保存する。
確定model値の保存はSDK ackを待たず予約し、最新値を250msでまとめてMutex外から書く。

I05では`open_terminal(session)`で固定footclientによる追加を予約し、実window mapまでCoreで直列化する。
`show_window(session,scene,window,slot)`は表示枠0/1を選び、`close_window(session,scene,window)`は個別closeを送る。
これらのwindow操作は現session/sceneに束縛し、表示切替とcloseでは入力を解除する。
slotは旧targetのdestroy ack後だけ再利用する。SDK registration一つに対しEntity別bindingを持つ。

I04では`resize_logical(target,width,height)`、`set_physical_size(target,size)`、
`physical_size_applied(target,size_command,size)`を追加した。
logical要求は320×200〜6144×6144。窓の現在の描画バッファと論理サイズから装飾の余白と描画倍率を求め、各バッファが6144 px以内に収まる論理寸法を使う。`size`は`{width_m,height_m}`で両方0.25〜9mの有限値。
SDKの適用ackは元のsize command IDと希望値が一致する場合だけ受け付ける。
initial defaultのsize commandはnullで、全target tupleの世代照合は同じように行う。
configureのackと新画像commitは別で、5秒未応答はwindowのresize診断へ記録し、旧画像を維持する。要求面積が2048×2048 pxを超える場合は画像転送に20秒、両手操作ではSDK表示確定まで合計25秒を待つ。
SDKのphysical sizeだけを変えた場合はWayland configureを発行しない。

B03では`scene_ready`・`set_xr_state`・`reset_input`と、Activity可視性を独立に伝える`set_activity_state(visible: bool)`を実装する。H01でdebug用`helper_probe(nonce)`を追加し、releaseではNOT_READYとする。R01–R03では`nativeAttachSurface`と`surface_lost(target)`を追加し、targetは全tupleを含むstrict objectとする。detach受付と実際の`surface_detached {target}`を区別する。未実装tagは拒否する。`onPause`でSDKのXR状態を上書きしない。runtime再作成後はhostが最新のscene/XR/Activity状態を再送する。

runtime configはschema 1と、省略可能な`paths: {native_library_dir, files_dir}`。T02で`installation`と`profiles`（最大一件）を追加した。profileのfieldはschema/profile_id/installation/username/host_keyだけで、NativeCreate前にinstallation束縛とEd25519 pinを検証する。接続先は127.0.0.1:8022固定、通常commandは登録済み`profile_id`だけを指定する。pathはApplicationのContext由来だけを渡し、command/ADB intentから指定しない。native側でも絶対path・NUL・長さを検査する。H01の子processとpipe readerは専用I/O workerが所有し、coreの停止完了はworker回収後とする。

通常command 256件・UI event 128件と別に、停止flag・入力解除flag、failure/stopped各1件の予約枠を持つ。入力解除の安全効果は通常queueがBUSYでも伝えるが、BUSYを返したcommandの完了eventは発行しない。eventは既発行の通常event→failure→stoppedの順でpollし、Stopped通知後に古いruntime_ready等を返さない。

Rust→Kotlin: `runtime_ready`、`create_panel`、`destroy_panel`、`set_panel_pose`、`set_panel_size`、`set_panel_title`、`set_background`、`surface_detached`、`session_state`、`failure`、`stopped`。window commandには全世代tupleとcommand_seqを含める。Kotlinは`adapter_applied`/`adapter_failed`を返し、Rustの希望値とSDK適用値を区別する。

D02のcreate/destroyは、poll eventを消費するHostとSDK ownerの間で要求を失わないよう、
`runtime.panels`の最大16件のcommand表で配送する。行は`command_seq/action/target/applied/error`。
ackまで同じ行を保持し、同windowの次世代はdestroy ack後に生成する。
`adapter_applied`/`adapter_failed`は`request_id/command_seq/target/action`を必須とする。
createの成功ackは実present後、destroyの成功ackはnative detachとSDK Entity破棄後に送る。
`nativeAttachSurface`は診断用、`nativeAttachWindowSurface`はmapped windowの希望tupleを検査する通常用とする。
通常`start_app`はtarget-driven callback、debug `app_probe`はvirtual callbackで、同Displayで混在させない。
詳細と受入範囲は[foot描画検査](../features/wayland/foot-render-checks.md)を参照する。

T01で追加するcredential専用JNIは通常command/診断と分離する:

```kotlin
external fun nativeGenerateIdentity(): ByteArray
external fun nativePublicKey(privateKey: ByteArray): String
external fun nativeProvideCredential(
    handle: Long, session: Long, requestId: Long, privateKey: ByteArray
): Int
```

生成結果は暗号化前のOpenSSH形式Ed25519秘密鍵。Kotlinはworkerで生成/暗号化し、平文をfileやStringへ保存しない。公開鍵導出後も一時ByteArrayをfinallyで消去する。接続ではRustがhost pin照合後に`credential_required(session, request_id, profile_id)`を発行し、Kotlinが復号して`nativeProvideCredential`へ渡す。native側は長さ上限16 KiBと待機中requestを検査し、一度だけ受け取る専用slotへ所有copyする。終了/失敗/取消時はslotと鍵objectを破棄し、可能なbufferをzeroizeする。JNI受理後にKotlin側bufferを消去する。期限切れ/旧sessionはSTALE。公開鍵以外をnativeSnapshot/nativePoll/logcatへ混ぜない。これらもこれから実装する独自APIである。

## queueと上限

| 資源 | 初期上限・処理 |
| --- | --- |
| UI→core通常command | 256件。満杯はBUSY。pointer motion/poseだけ最新値へcoalesce可能 |
| 停止・focus喪失・入力解除 | 通常queueとは別のatomic flags/mailbox。満杯で失わない |
| Rust→UI command | 128件。pose/size/titleは同一targetへcoalesce。create/destroyが入らなければ新規割当を停止しFailedを通知 |
| render snapshot | windowごとに描画中1＋最新待機1。古い待機画像を所有権ごと解放 |
| 論理toplevel / 表示panel | 8 / 最初1、I05後2。診断UIとpassthroughは別に消費を観測 |
| client / surface | 4 / 合計64。超過は対象clientへprotocolエラー/切断 |
| buffer | width/height 1〜6144、最大144 MiB。stride/offset込みの実mappingも検査 |
| SHM mapping | 全アプリ共通。Wayland 接続ごとに 1 GiB・64 pools、compositor ごとに合計 1.25 GiB |
| 所有済みpixel | 全体384 MiB。cache・pending・描画中の重複参照は同じallocationとして計上 |
| SSH forward channel | 8。同時copyを無制限にspawnしない |
| exec診断出力 | stdout/stderr各64 KiB ring。上限後も読み捨てを続ける |

モデル/制御threadは10 ms以内の周期を目標に停止flagを確認する。上限は性能保証ではない。予算不足は明示エラーにし、clientのbufferをまだ参照中にreleaseして空きを作らない。snapshotを描かずに捨てても、protocolのcommit/release処理は完了させる。

## 座標・画像・resize

- `LogicalSize`はWayland単位、`BufferSizePx`はpixel、`PhysicalSizeM`はmeter。暗黙変換しない。
- MVPの初期logical sizeは1024×768、buffer_scale=1、normal transform、panelは1.2×0.9 m。既存診断Compose panelの1.2×0.8 mとは別target。
- coreのUV規約は左上(0,0)、右下(1,1)。SDKのUVがこの規約かをI01で実測し、Kotlin側で一度だけ補正する。
- pixelはpacked RGBA8、premultiplied alpha、上から下の行順へ正規化してthread間で渡す。Wayland ARGB8888/XRGB8888のlittle-endian byte orderを直接RGBAと解釈しない。
- popup/subsurfaceのoffset、window geometry、letterboxを一つの変換関数へ集約し、描画とhit testで同じ変換値を使う。
- 物理拡大はpanelサイズのみ。logical resizeはconfigure/ack/新commit、producer buffer寸法は別操作。ackだけで新しい画像寸法に切り替えない。

## popupとclipboard

popupは親panelへ合成し、親rectangleでclipする。hit testも同じclipを使う。
明示grabはseat・pointer press serial・親focus・親子順を確認し、window IDは親のままkeyboard surfaceを切り替える。
外側の最初の押下はpopupの解除として消費する。親破棄・入力reset・Escでも解除する。

clipboardは同じWayland Display/session内のUTF-8 textに限定する。
selection設定にはkeyboard focusと入力serial、receiveにはfocus/selection世代を要求する。
1 MiB、Coreが扱うFD転送全体5秒、同時4本、offer64個を上限とし、EOFとUTF-8検査後に受信側pipe/socketへ渡す。
Waypipe等の仲介がbufferへ受け取った後、最終アプリが消費するまでの時間はこの期限では保証しない。
途中の失敗ではFDを閉じ、上限超過の送信側は期限まで上限付きでdrainする。
本文をdiagnostics/logへ含めず、所有client消失・取消・focus変更・session終了で転送を回収する。

## lifecycleとerror

Runtime: `Starting → Ready → Stopping → Stopped`、回復不能なら`Failed`。
製品session: `Disconnected → Connecting → Authenticating → Forwarding → StartingRemote → Running → Stopping → Disconnected/Failed`。
window: `Created → AwaitingInitialCommit → Configured → Mapped ↔ Unmapped → Destroyed`。
Surface target: `Absent → Attaching → Active → Detaching → Absent`、loss時は`Lost`。

XR `FOCUSED`は入力可能、`VISIBLE`は表示可能だが入力不可。それ以外は描画抑制・入力解除。scene/Surfaceの有無、Activity再生成、transportの状態と独立させる。

安定error code: `CONFIG_INVALID`、`CREDENTIAL_INVALID`、`KEY_LOST`、`CREDENTIAL_IO`、`JNI_FAILURE`、`SURFACE_LOST`、`EGL_INIT_FAILED`、`RENDER_STALLED`、`HOST_KEY_UNKNOWN`、`HOST_KEY_MISMATCH`、`AUTH_FAILED`、`CONNECT_TIMEOUT`、`AUTH_TIMEOUT`、`EXEC_TIMEOUT`、`SSH_CONNECT_FAILED`、`SSH_IO_FAILED`、`FORWARD_DENIED`、`REMOTE_EXIT`、`HELPER_EXEC_FAILED`、`PROTOCOL_ERROR`、`RESOURCE_LIMIT`、`CLEANUP_FAILED`。補足messageは秘密情報・入力文字・pixelを含めない。再試行可能かと責任領域も返す。

停止の順番とdeadlineは[Phase 6](phase-6.md#l01)が正本。同期GL callをtimeoutで安全に強制終了できるとは仮定しない。GL thread停止が詰まった場合はruntime再利用を拒否し、旧NativeWindowを別threadから解放しない。
