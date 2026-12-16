# Rust / Kotlin Deep: 評価手順

初期の構文試作後、コンパイラの参照統合前に定める基準。測定は製品受入とは無関係。
対象は da3c9e8f の tracked blob。初期試作の測定を事前の合否判定に流用しない。

- 正例: Kotlin の同名 overload と Rust の同名メソッドを各2件。参照先の名前だけでなく宣言位置まで一致させる。精度・再現率ともこの小標本で 100% を要求する。欠測・曖昧は成功に数えない。
- 負例: 不一致の SHA、異なるビルド設定、重複する class、解決できない動的 dispatch を確定扱いしない。
- 実コード: TerminalImages.load → NativeBridge.nativePtyImage → bridge.rs と、RuntimeUiChanges.start → nativeWaitForUiChange の2経路を順逆に照合する。
- キャッシュなし、初回キャッシュあり、再利用時の出力バイト列を比較する。Ubuntu Desktop の同一環境で /usr/bin/time による壁時計、最大 RSS、JSON サイズを記録。構文全件は 30 秒・1 GiB 以下、温キャッシュは全件より高速、slice は指定バイト以下が目標。コンパイラの実行時間は別計測。
- 結果は言語別・プロファイル別に記録し、正解未整備の全件グラフで precision / recall を主張しない。
