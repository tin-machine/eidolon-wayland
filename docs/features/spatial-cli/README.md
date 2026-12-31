# 空間CLI（#201）— 設計と第一歩

> 状態: **提案＋host側の第一歩を実装**。Quest実機での表示・操作は未検証であり、
> 本書の記述を実機受入れの証拠とは扱わない。

ターミナルやスクリプトから、通知・付箋などの小さなオブジェクトをMR空間へ
出すための機能（[Issue #201](https://github.com/tin-machine/eidolon-wayland/issues/201)）。
本書は全体設計と、今回実装した範囲・残りの範囲を区別して記録する。

## 全体像

```text
Termux / Linuxホスト                    Quest（Eidolonアプリ）
┌──────────────────────┐   転送（後続）   ┌────────────────────────┐
│ eidolon-spatial CLI  │ ───────────────▶ │ 依頼の受信・検証        │
│  notify / pin / list │   SSH経由の      │ 通知オーブ／付箋カード  │
│  clear               │   既存経路を想定 │ の描画と操作            │
└─────────┬────────────┘                  └────────────────────────┘
          │ 原子的に書き出す
          ▼
   JSON spool（schema 1）
```

CLIと描画を直接つながず、検証済みの依頼JSONを境界に置く。これにより、

- CLI側はhost上で単体テストできる
- 転送方式（SSH相乗り／専用ソケット）を後から差し替えられる
- 描画側は依頼の形式だけを契約として実装できる

## 今回実装した範囲

`scripts/termux/eidolon-spatial`（Python 3、依存なし）:

```sh
eidolon-spatial notify "build done"
eidolon-spatial notify --color violet --ttl 60 "テストが終わりました"
eidolon-spatial pin notes.md
eidolon-spatial pin --text "あとで確認" --color yellow
eidolon-spatial list [--json]
eidolon-spatial clear [--id <IDの先頭>]
```

- 依頼は spool ディレクトリへ1件1ファイルで原子的に書き出す
  （一時ファイルへ書いてから `os.replace`。途中状態のファイルは見えない）。
- spool の場所は `--spool-dir` > `$EIDOLON_SPATIAL_SPOOL` >
  `$XDG_DATA_HOME/eidolon/spatial-spool`（既定 `~/.local/share/...`）。
- ディレクトリは `0700`、依頼ファイルは `0600` で作る。
- spool は最大64件。超えたら古い依頼から削除する。
- 壊れた依頼ファイルがあっても `list` は失敗せず、件数だけ報告する。

検証は `scripts/tests/test_eidolon_spatial.py`（host上のunittest）。
Quest実機・Termux実環境での動作は未確認。

Android側も受け口まで実装した:

- `SpatialObjects.kt`: schema 1 の依頼モデル、CLI側と同じ上限での再検証、
  件数上限・期限切れ・重複排除を持つストア。
- `SpatialObjectsPanel.kt`: ランチャーの「空間」タブで通知・付箋を
  色・送信元ホスト・残り時間つきで一覧し、削除・全削除ができる。
- 検証は `SpatialObjectsTest`（JVM単体テスト）。実機での表示は未確認。

## 依頼プロトコル（schema 1）

```json
{
  "schema": 1,
  "id": "32桁の16進数（uuid4）",
  "kind": "notify | pin",
  "text": "本文",
  "title": "pinをファイルから作った場合のファイル名（任意）",
  "color": "teal | violet | yellow | pink | green | gray",
  "ttl_seconds": 30,
  "created_at": 1767225600,
  "created_at_ms": 1767225600000,
  "source": { "host": "送信元ホスト名" }
}
```

| 項目 | 制約 |
| --- | --- |
| `text` | notifyは2000文字まで、pinは16000文字まで。空文字と制御文字（改行・タブ以外）は拒否 |
| pinの元ファイル | UTF-8テキスト、16384バイトまで |
| `ttl_seconds` | 1〜86400。pinの既定は `null`（無期限） |
| `color` | 上記の列挙のみ。送信元ホストの色分けに使う想定 |

将来の種類（グラフ `chart`、タイマー `timer`、画像 `image`）は、同じ
schemaに `kind` を追加する形で拡張する。未知の `kind` や schema 番号違いの
依頼は、受信側が黙って捨てるのではなく件数を数えて報告すること。

## 安全性

- 任意のスクリプトが空間を埋め尽くさないよう、件数上限（64件）と
  本文・ファイルサイズの上限をCLI側で強制する。受信側でも同じ上限を
  再検証すること（spoolは信頼境界の外にある）。
- spool は同一UID内でのみ読める権限にする。別ホストからの依頼は、
  既存のSSH鍵・pinの仕組みで認証された経路だけを通す想定で、
  認証なしのネットワーク受け口は作らない。
- 付箋の内容は部屋に残り続けるため、受信側では自動消去（ttl）と
  設定での無効化を必須とする。

## 残りの範囲（後続の作業）

1. **転送**: 認証済みSSH接続上の one-shot exec 方式（shelf取得と同じ型）を
   採用する。control channel への相乗りは、付箋本文がframe上限を超えうること、
   検証違反でセッション全体が落ちる既存契約、helper hash allowlist の更新が
   必要なことから避ける。取得側 `scripts/termux/eidolon-spatial-fetch.py` は
   実装済みで、spoolを検証して最大16件をJSONで返し、期限切れを削除する。
   Rust側の one-shot exec 関数（`launcher::spatial_fetch` / `spatial_ack`、
   256 KiB上限・8秒timeout・ID検証つき）に加え、セッションループでの
   定期取得（3秒間隔、同時実行1件、失敗時backoff、ack待ちの間は新規取得停止）と、
   `catalog_ui` の `termux_spatial` バッチ経由で Kotlin が
   `SpatialObjects.offerBatch()` して `spatial_ack` コマンドでIDを返し、
   Rustが spool から消す配線まで実装した。ack が来なければ再送され、
   受け側ストアのID重複排除で吸収する（at-least-once）。消費は
   TermuxShelfSession の slot 0 のみ。Quest実機・Termux実環境では未検証。
   別Linuxホストからの依頼は、Termux ローカルの spool とは別の経路が要る。
2. **描画と操作**: 一覧パネルは実装済み。残りは、窓とは独立した
   空間配置（通知オーブ／付箋カードとして部屋に置く）、つかんで
   移動・捨てる操作、出現位置のルール。
3. **種類の追加**: グラフ、タイマー、画像。
4. **永続化**: 付箋の位置・内容を再起動後も残すか、元ファイルへ
   追随するかの判断。

## Issue #201 の受け入れ条件との対応

| 条件 | 状態 |
| --- | --- |
| コマンド一発で通知と付箋が空間に現れる | CLI・依頼形式・受け側モデル・一覧パネル・転送配線まで実装。空間配置と実機確認は後続 |
| オブジェクトの移動・削除が実機で操作できる | 削除はパネルに実装。移動と実機確認は後続 |
| 送信元ホストが判別できる | 依頼の `source.host` と色をパネルに表示。実機確認は後続 |
| 上限を超える依頼で空間が埋まらない | spool上限64件と古い順の削除を実装・テスト済み |
| Quest実機で視認性と操作感を確認する | 未実施 |
