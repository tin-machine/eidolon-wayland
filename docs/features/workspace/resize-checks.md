# 論理resizeと物理サイズの検証

## 両手リサイズと eidolonctl

通常のアプリ窓は、片方の Touch の側面グリップ、または素手の親指と中指で掴むと移動できる。掴んだ瞬間は元の角度を保つ。窓を動かすと徐々にこちらを向き、移動量が約 4 cm（前後倍率を掛ける前）に達すると窓の正面が視点を向く。途中で離せばその位置と角度で止まる。もう片方の手で同じ窓を掴むと、その位置と角度から両手リサイズに移る。

同じ窓の本文に左右のレイを向け、Touch なら左右のグリップ、素手なら左右の親指と中指を順に閉じる。枠が出たら左右の間隔と高さの差を変える。最初に片方を離した時点で論理サイズを一度だけ要求する。素手の人差し指ピンチと Touch のトリガーは通常のクリックとドラッグに使う。確定前に片側の追跡が切れたときは両側をいったん離して掴み直す。

窓の右上の「リサイズ」を押すと、その窓に「左右の掴み待ち」が表示される。枠が出る前なら同じボタンでも取り消せる。待ち状態は30秒で終了する。両側を掴むと枠と「広げて片側を離す」が出て、通常の両手操作と同じ経路で確定する。

debug APK の `adb logcat -s EidolonSurface` と診断の `adapter.trace` には、左右別の追跡、掴み、窓へのレイの到達、押下の結果、取消理由を記録する。素手の状態は変化時に記録する。例えば `released_before_preview` は両側が揃う前の解放、`tracking_lost` は掴んだ側の追跡喪失を示す。

開発 PC で ADB 接続を確認してから、Quest で Eidolon の debug APK を起動する。以下の例は `window list` の行から窓 ID と世代を拾い、右のレイを右上に動かして確定する。座標系の原点は窓の中央で、単位はメートル。最初の三成分がレイの始点、残りの三成分が方向。例の始点は窓面の手前 1m にある。

```bash
ctl=(scripts/eidolonctl --adb /opt/android-sdk/platform-tools/adb --serial "$QUEST_SERIAL")
"${ctl[@]}" window list --json
# ID と GENERATION は一覧の同じ行から設定する
"${ctl[@]}" window show "$ID" --generation "$GENERATION"
"${ctl[@]}" window resize "$ID" --generation "$GENERATION" --left press --ray -.2 0 -1 0 0 1
"${ctl[@]}" window resize "$ID" --generation "$GENERATION" --right press --ray .2 0 -1 0 0 1
"${ctl[@]}" window resize "$ID" --generation "$GENERATION" --right move --ray .5 .16 -1 0 0 1
"${ctl[@]}" window resize "$ID" --generation "$GENERATION" --right release
"${ctl[@]}" window resize "$ID" --generation "$GENERATION" --right status
"${ctl[@]}" window list --json
```

`window show` は、対象が畳まれた窓グループの背面なら既存のグループ展開を要求し、その世代が表示されたことを一覧で確認する。すでに表示されていれば `already_visible` を返す。

`press` と `move` に `--ray` を指定する。取消を検査するには `release` の手順で `--left lost` を送る。`status` は確定中の世代交代をまたいで操作開始時の世代で照会できる。次の操作は `window list` の新しい世代を使う。CLI の合成入力と物理入力の受入記録は別々に採る。 [#99](https://github.com/tin-machine/eidolon-wayland/issues/99) · [#101](https://github.com/tin-machine/eidolon-wayland/issues/101)

### 2026-11-26 Quest 3 の CLI 試験

APK 161（`6a0e626`）で製品ランチャーから Calc と Alacritty を同時に起動した。別々の窓を左右で指定した操作は `busy` となり、同じ窓を掴んだプレビュー中も論理サイズは維持された。追跡喪失を送ると取消になった。通常の停止・切断でもプレビューと試験の二窓を回収できた。

Calc は片側の解放で 1024×768 から 1280×905 に変わり、同じ窓の表示世代が 2 から 4 に進んだ。Wayland の configure、ack、commit は serial 7 で一致し、描画 frame 11 の画像寸法も 1280×905 だった。SDK は約 1.50×1.06 m を適用済みと報告した。Alacritty は 1024×768、世代 1 のままだった。確定後の二回目の解放は `not_held`、別窓からの照会は `stale` になった。

`window show` は、表示中の Calc で `already_visible` を返し、古い世代の指定を拒否した。畳まれた窓グループからの表示はこの実機試験の残件。debug APK の manifest で DUMP 権限付き受信口を、release APK で受信口が存在しないことを確認した。

Ubuntu Desktop 上で Host 全検査、Android の JVM テスト 546 件、lint、debug／release APK の生成を確認した。Quest の native `pointer-wire` は成功した。通常 SDK の `pointer` 検査は試験用ターミナルの接続取消待ちでタイムアウトした。Touch、素手、Calc の行・列とセルへのクリックの目視確認は実機受入の残件。

### Calc の無応答と表示範囲

APK 162（`ce3cada`）では、製品ランチャーから専用の Calc を開き、その systemd unit だけを一時停止した。5秒後に CLI が取消となり、論理1024×768、物理1.2×0.9 m、描画 frame 8 を維持した。再開後、元の論理寸法を通知した configure に対して、Calc は同じ1024×768の frame 10 を描画した。改めて両手で掴むと、1280×905 へ確定した。リサイズ本体の論理要求は片側の解放につき一件で、タイムアウト時だけ元の寸法の復元通知を一回送る。

別の専用プロファイルで空の Calc を開き、プレビュー前・プレビュー中・確定後の表示範囲を UNO の XViewPane で取得した。プレビューの間は29行・11列を維持し、確定後は37行・14列に増えた。ズームは100%で一致した。[LibreOffice XViewPane](https://api.libreoffice.org/docs/idl/ref/interfacecom_1_1sun_1_1star_1_1sheet_1_1XViewPane.html)

APK 165（`371277b`）で、同じ無応答と再試行を行い、保存された配置も照合した。無応答中と再開後の保存値は1024×768・1.2×0.9 mだった。新しい操作を確定させると、描画と SDK の適用後に1280×905・1.50×約1.06 mが保存された。検証後は通常の操作パネルから元の寸法に戻した。

### 通常ポインターと畳んだ窓の表示

APK 164（`64649c6`）の通常 SDK `pointer` 試験は、Quest で実際に交差したレイのUVとワールド位置を照合し、foot に押下、捕捉を保ったドラッグ、解放、スクロールを届けた。再入力と製品UI復帰まで12段階で確認した。run `20261126T211422-9d9e69e1`。

同じ版の `window-groups-cli` 試験は、検証用の2枚のfootを通常の製品ウィンドウとして開き、畳んだ背面を `window show` で展開した。CLI の一覧は同じ ID と世代で `visible: false` から `true` に変わり、SDK 側の配置適用も一致した。試験窓とそのSDKリソースの回収、製品設定の復帰を確認した。

### Calc の描画とクリック座標

Quest 3 で専用の Calc を開き、着色セルの矩形を Wayland から受け取った画像で測った。SDK がその画像の世代と描画フレームを表示中に、セル中央へレイを当て、通常のポインター経路で押下と解放を送った。実際に選ばれたセルは Calc の UNO API で確認した。測定用の入口と画像解析は検証用 APK にだけ入れた。

最初は AT-SPI のウィンドウ相対座標で D10 を狙い、D8 が選ばれた。Qt6 の AT-SPI 矩形は `[279,322,82,17]`、Wayland 画像上の D10 は `[281,351,83,18]` だった。以降は描画画像で測った位置を使い、D10 の選択と押下・解放各一回を確認した。

Calc では論理サイズと SDK の物理サイズが適用された後にも再描画が入り、CLI が確定を見失う場合があった。元のリサイズの configure と ACK は serial 14、後続の描画は serial 16 だった。APK 166（`1d802f4`）では、Wayland が受理した要求 ID と対象世代に対応する ACK 済み画像の寸法を記録し、後続の描画が入っても現在の描画と SDK の適用を確認できるようにした。

この修正を含む検証用 APK 166（`3ed95d5`、run `20261126T215002-1682210`）で、D10 を選択してから両手 CLI で確定した。論理寸法は1024×768から1280×905、描画世代は2から4に変わった。Calc はズーム100%のまま29行・11列から37行・14列に増えた。新たに表示された L30 へ描画 frame 19 のセル中央からレイを当てると、UNO は L30 の選択を報告した。D10 の色付き矩形は前後とも83×18 pxで、SDK 適用済みの寸法から換算すると約97.27×21.09 mmだった。

同じ窓を再び両側から掴み、プレビュー中に左の追跡喪失を送った。世代と論理・物理寸法、Wayland の確定記録を維持したまま、frame 25 の D10 を通常のポインター経路で選べた。3回のクリックはいずれも押下と解放が一回ずつ届いた。専用 Calc と systemd unit の回収、元の配置、標準 APK 166 の復帰を確認した。

標準 APK 166（`1d802f4`）でも別の専用 Calc で無応答を再検査した。5秒で取消となり、確定記録は空のまま論理・物理寸法と保存値を維持した。再開後は元の寸法の frame 9 が描画され、新しい操作で serial 8 の1280×905が確定した。通常の操作で試験窓を閉じ、元の配置に戻した。

### 装着して確認する手順

標準 debug APK で試験用 Calc を一枚開き、左右 Touch と素手の各回を同じ初期寸法から始める。通常クリックは Touch のトリガー、素手の人差し指と親指のピンチを使う。

1. 初期表示の D10 をクリックする。同じ窓を両側から掴んで幅と高さを広げ、枠を約2秒表示した後、片側だけ離す。
2. 行と列が増え、文字の見かけの大きさが保たれているかを見る。新しく見える L30 をクリックし、Calc の選択セルと一致することを確認する。
3. 再度掴んで枠を出し、片側の追跡を失わせる。枠が消えて確定済みの寸法が保たれ、追跡復帰後に D10 をクリックできることを確認する。

各回で `two_hand_resize.input` に記録された `CONTROLLER` または `HAND` と、プレビュー、対象世代、描画フレーム、Calc の選択セルを照合する。HMD での文字の見え方は装着者が記録する。左右 Touch と素手の実操作は受入待ち。

## 初回の論理リサイズ検証

2026-11-05、I04実装中。HMD視認と物理入力の受入れはPhase 5の最後に行う。

## 要求・ack・画像を分ける

`native/model/src/resize.rs`は希望logical size、送信serial、ack serial、
configureで提示したsize、commitされたserial/sizeを分ける。ユーザー要求は幅320〜2048、高さ200〜2048。
一つのconfigureを待つ間の追加要求は最後のサイズへまとめる。
既に送ったserialは不透明なu32のticketとして管理し、数値の大小で新旧を判定しない。
focusのActivated更新が同じサイズを含む別configureを発行した場合も追跡する。

ackだけでは画像を切り替えない。既知のack serialと、要求送信後に更新されたroot contentを対応付ける。
要求値と異なる正当な実寸法は`adjusted`で報告し、完全一致の`applied`と区別する。
新contentのない空commitでは旧owned snapshotを保持し、同じViewportを描画と入力に使う。
5秒未応答はwindowごとの`RESIZE_TIMEOUT`とし、SSHやアプリ全体を失敗させない。
遅れて届く正しい画像、新しいサイズ要求、unmapも区別する。
未応答clientの履歴は64 ticketまでとし、無制限に増やさない。

modelのserial wrap/古ack/空commit/timeout/範囲・履歴上限と、実Wayland clientの
11 checkpoint（要求coalesce、ack、空commit、clientによるサイズ調整、完全一致画像、timeout、遅い画像、unmap）をhostで検査する。
target readinessを失った状態でも新画像のprotocol処理が進むことと、
physical commandがconfigureを送らず古いsize ackを拒否することも独立に検査する。
このhostのtarget lossは実Android Surface破棄の証明とは分ける。
fixtureのtimeoutはownerへ渡す仮想clockで進め、実機で5秒待った証拠とは区別する。
独立した実画像二回の更新前後で旧owned snapshotの不変性を確認する。

## メートルとproducer pixel

physical sizeは0.25〜3mの有限値で検査し、logical resizeと別commandで管理する。
SDKの`Scale` componentでパネルを拡大し、producerは実EGLで観測したpixel寸法を報告する。
producerの寸法は確定した論理サイズに合わせる。装飾がある場合は外周を含む描画範囲を使う。
長辺が4096ピクセルまでは等倍で描画する。4096ピクセルを超える場合は縦横比を保ち、長辺を4096ピクセルに縮小する。
描画面の寸法が変わる場合は、旧世代の回収が済んでから新しい面を作る。
メートルだけの拡大ではWayland configureを送らない。

希望サイズとSDK適用済みサイズは別に報告し、全target tupleとsize command IDでackを束縛する。
SDK 0.15.0の`appliedScale`は内部テスト用APIで、Build75がKotlin compileに失敗した。
publicなJVM getterがあるだけでは製品用Kotlin APIの保証にならない。
可視性抑制やreflectionを使わず、Build76では公開`Scene.lineSegmentIntersect`から
既知UVの二点を実測する方式へ変更した。
Entityの希望Poseとphysical寸法からworld rayを作り、実hitのEntity・UV・world pointが
一致した後だけ適用ackを返す。単に希望componentを読み直して適用済みとはしない。
これは固定geometryの計測であり、controllerの生入力は採取しない。

UIには800×600、1024×768、1280×720の画面サイズと、独立した表示拡大を追加した。
変更中・未応答を表示し、縦方向にscrollして操作できるようにした。

## 再現

```bash
scripts/check-host --suite all
EIDOLON_ARTIFACT_ROOT=/absolute/private/work/builds scripts/build-android 82
adb -s "$QUEST_SERIAL" install -r /absolute/private/work/builds/RUN/eidolon-debug.apk
scripts/quest-install-launcher --serial "$QUEST_SERIAL"
scripts/quest-install-shm-fixture --serial "$QUEST_SERIAL"
scripts/quest-check --serial "$QUEST_SERIAL" --case resize-wire --instrumentation
scripts/quest-check --serial "$QUEST_SERIAL" --case resize-native --instrumentation
scripts/quest-check --serial "$QUEST_SERIAL" --case resize
```

`resize`は通常Host→SSH→Waypipe→footで800×500と1280×720を要求し、
実renderのcontent frameが新window画像に追いつくのを待つ。
さらに1.44×1.08mへ拡大してconfigure/producer pixelが変わらないことを確認し、
拡大後のSDK rayから合成クリックと固定keyを送って配送・停止・通常UI復帰を検査する。
物理キー入口や文字の可読性の証明にはしない。

raw receipt、build log、失敗と再開メモは、その都度読む`codex-work-root`の
`eidolon-phase5-implementation/`へ保存する。

## 実footのcell丸めから設計を修正

Build79の実機foot画像はlogical 1023×762、producerは1024×768だった。
端末のfoot 1.28.0同梱`foot.ini(5)`では、`resize-by-cells`は既定yesで、floating windowを
cellとpaddingの単位へ丸めると説明されていた。
[xdg-shellのconfigure仕様](https://raw.githubusercontent.com/wayland-mirror/wayland-protocols/main/stable/xdg-shell/xdg-shell.xml)も
通常toplevelの寸法をhintとし、cell単位の小さいサイズを認めている。
そのため、最初の実装にあった「要求と同じpixel寸法でなければtimeout」は修正した。
既知serial・root contentの対応は維持し、実寸法は別に保持する。古いserialの画像が
新しい希望値と偶然同寸法でも、最新要求のack済みとは扱わない。
modelと実client fixtureで`adjusted`→完全一致への遷移、serial wrap、空commitの回帰が成功した。

Eidolonが起動するfootには`--override=resize-by-cells=no`を指定し、pixel presetへpaddingで対応させる。
ユーザーのfoot設定やshell profileは変更しない。この指定でgeneric client側のサイズ調整を隠さず、
generic modelは上記のとおり異寸法も正しく扱う。
Build80でmatching launcherを配備し、実footのlogical sizeが1024×768となることを確認した。
二回目のImageReaderを800×600へ変更してもlogical sizeは1024×768で、producer寸法と独立していた。
Build76のnative resize-wireはrun `20261105T175035-7be9c906`で成功した。
通常SDKのrun `20261105T175041-31f2588d`はアプリ起動前にtimeoutした。
アプリPIDなし・アプリlog 0byteで、QuestのGuardianDialogActivityが前面、端末はAwake・給電中だった。
private screenshotには「ルームで位置を見つける」「近くの明かりをつけてください」と表示され、
トラッキングなしで続行する変更は行っていない。
これはresize処理中の失敗とは異なり、SDK case自体が始まっていない。

Build80ではnative resize-wire、ImageReaderのfoot描画、pointer-wire、US/JIS keyboard-wireが成功し、
debug/release・lint・package、Rust全97test、実APKのPython53test・launcher16testも成功した。
追加reviewで修正した空commitの旧画像serial保持と、clientのサイズ調整もこの版に含む。

## 実Surface再生成をまたぐ検査

`resize-native`はAPKの実SSH→Waypipe→foot→Smithay→Android EGLを使い、
ImageReader二世代で800×500から1280×720へのresizeを検査する。
サイズ変更要求と旧Surfaceの解除を連続enqueueし、再生成後に新画像がpresentされること、
旧targetの要求が`STALE`となること、再開後の固定合成key・click・scrollと全停止を確認する。
通常SDKの可視性通知を使わないnative instrumentationであり、SDKパネルの視認・物理入力とは分ける。

Build81のrun `20261105T185904-5d9b252b`では、Surface喪失時に`awaiting_ack`、
再生成後に1280×720 `applied`、旧target拒否まで成立した。
その直後の検査が、新画像frameへGPUが追従する前に即時assertし失敗した。
50msごとに出力するfixtureでは画像更新と描画の間に差が生じるため、
既存の「新画像とpresent済みframeが一致したsnapshotを待つ」処理へ揃えた。

Build82のrun `20261105T190618-dafa7c3b`では、この実Surface喪失・再生成・入力・停止の全経路が成功した。
wire fixtureもrun `20261105T190632-88a0c277`で成功した。
APK SHA256は`57b313995aef7b435c88d68f9b7bef01041ae7522e08c214ff041b4feb8f2d82`、
source digestは`4e906e5f0a56bf78b6765447652d2616872d84ef57dd3bcfa5e94dd5d364d6d5`。
Build82のdebug/release・lint・packageと実APKのPython54testも成功した。
SDKのphysical寸法計測と通常SDK resize、物理操作を含む最終受入れは残件で、I04完了とはしない。

## 通常SDKで判明した描画待ちと設定保存の問題

追跡復帰後のBuild94 `20261105T230528-a4d847a6`は端末側が成功を報告したが、PCが拒否した。
入力後のwindow frameは8、SDK側content frameは6で、新しい画像の受領から描画までを待っていなかった。
float比較の誤差ではなく、検証caseの早期記録が原因だった。
初回表示・クリック・文字入力後も新しい画像の描画を待ち、PCの描画条件は維持した。
入力後だけ画像が古い負例も追加した。この失敗記録を後から合格へ読み替えない。

併せて、resizeが製品の配置設定を保存し、次の固定寸法テストへ影響し得ることが分かった。
resize/pointer/keyboard/foot/rayをnonce別の設定へ隔離し、終了時は製品runtimeへ戻す。
停止時の設定flush後に元ファイルのdigestを採り、検証後も不変であることと、
新しい製品runtimeのFOCUSED・診断パネル3frame・remote回収完了を確認してから結果を公開する。
既存の製品設定を削除して検査を通す方式にはしない。

Build97の通常resize `20261105T233922-858fea09`は、修正後の描画待ち・SDK ray・入力・設定隔離・製品UI復帰まで成功した。
同版のpointer `20261105T233929-31f4903e`、keyboard `20261105T233936-b48ff363`、
foot `20261105T233943-122c24ab`も通常SDKで成功した。
これらの合成操作を物理入力の受入れには数えない。

Build99の通常resize `20261105T235302-e853dce0`でも、描画待ち・SDK geometry・入力・製品設定不変・通常UI復帰が成功した。
