# Third-party components

Eidolon Waylandの独自コードのうちライセンスを付与できる部分は、ルートの[MIT License](LICENSE)で公開しています。このMITは、以下の第三者コンポーネントを再ライセンスするものではありません。コピー・改変・リンク・バンドルした素材には、それぞれの上流ライセンスと権利表示が引き続き適用されます。

## L7a host test fixture

`scripts/tests/fixtures/mousepad-0.6.3.gschema.xml` は Mousepad 0.6.3 の
[固定source](https://github.com/xfce-mirror/mousepad/blob/65fbfe0459259f820fcc8b9c4dd454228304842a/mousepad/org.xfce.mousepad.gschema.xml)
を変更せずに検査用として保存する。Mousepad は GPL-2.0-or-later で配布され、
[COPYING](scripts/tests/fixtures/licenses/mousepad-0.6.3-COPYING) を併記する。
専用CIでは同じcommitから未改変Mousepadを一時的な検査packageとしてbuildする。
Mousepad本体やこのschemaをAndroid APKへ同梱する変更ではない。

## Termux 側の日本語入力（Fcitx5＋Mozc）

Quest の Termux 用に Fcitx5 5.1.23 のサーバー、Wayland 入力モジュール、候補表示用の Classic UI をビルドする。サーバーの `src/server/main.cpp`（Copyright 2016 CSSlayer）には、2026-11-23 に物理キーボード向けの入力モードを選ぶ変更を加えた。このファイルの上流ライセンスは **LGPL-2.1-or-later**。各ソースの著作権表示と SPDX 指定を保持する。[上流の該当ファイル](https://github.com/fcitx/fcitx5/blob/27cca6e0239938b2d53937061d0980c087856b22/src/server/main.cpp)・[LGPL 2.1 全文](scripts/termux/ime/licenses/Fcitx5-LGPL-2.1-or-later.txt)・[Eidolon の変更](scripts/termux/ime/fcitx-physical-keyboard.patch)・[固定したソースと Termux パッチ](scripts/termux/ime/fcitx-source.sh)

Mozc アドオンには別の権利表示がある。ビルド元の fcitx5-mozc はルートに BSD-3-Clause を掲げ、アドオンの一部ファイルには個別の LGPL 表示がある。Mozc 本体・辞書データ・リンクしたライブラリも、配布に含める版とファイルごとに確認する。[fcitx5-mozc の LICENSE](https://github.com/fcitx-contrib/fcitx5-mozc/blob/d55a0517e127c24def4d498d2428c39f956525ae/LICENSE)・[アドオン内の権利表示](https://github.com/fcitx-contrib/fcitx5-mozc/blob/d55a0517e127c24def4d498d2428c39f956525ae/src/unix/fcitx5/mozc_engine.cc)・[Mozc の固定版と辞書の照合手順](scripts/termux/ime/build-mozc)

現在は Termux または CI の中でビルドする。IME のバイナリは APK に含めず、IME の CI もダウンロード用成果物を作成しない。将来、改変版を Actions 成果物や Release で配布するときは、そのビルドの著作権・ライセンス表示と全文、変更したファイルの変更内容・日付、バイナリに対応する完全なソース（適用済みの変更とビルド・インストール用スクリプトを含む）を同じ配布場所から取得できるようにする。版を固定したソースアーカイブをバイナリと対で公開すれば、同じリポジトリで管理できる。[上流の LGPL 2.1 本文（第 1・2・4・6 条）](https://github.com/fcitx/fcitx5/blob/27cca6e0239938b2d53937061d0980c087856b22/LICENSES/LGPL-2.1-or-later.txt)

## 固定native依存

版・公式archive SHA256・build条件は[`native/deps.lock.json`](native/deps.lock.json)に記録する。
以下の著作権表示・license本文はrepositoryへ保存し、APKの`assets/licenses/`にも同梱する。

| component | 使用箇所 | license本文 |
| --- | --- | --- |
| Smithay 0.7.0 | Wayland protocol/SHMとGlesRenderer。[SHM計上・Android EGL loader・compiled keymap初期化・NUL/Android keymap FDの固定patch](native/patches/smithay/README.md)を適用 | [MIT](native/licenses/smithay-0.7.0-LICENSE) |
| libxkbcommon 1.8.1 | static libraryと自己完結keymapのparse | [上流のlicense集](native/licenses/xkbcommon-1.8.1-LICENSE) |
| xkeyboard-config 2.48 | US/JIS keymap生成元data | [COPYING](native/licenses/xkeyboard-config-2.48-COPYING) |
| Waypipe 0.11.3 C版 | APK同梱のPIE helper。[Android の librt](native/patches/waypipe/0001-android-libc-realtime.patch)と [IME キーマップ転送](native/patches/waypipe/0002-relay-input-method-keymaps.patch)のパッチを適用 | [MIT](native/licenses/waypipe-0.11.3-LICENSE.MIT) |
| LZ4 1.10.0 library | Waypipeへstatic link。CLIはbuildしない | [BSD-2-Clause](native/licenses/lz4-1.10.0-LICENSE) |
| Zstandard 1.5.7 library | Waypipeへstatic link。CLIはbuildしない | [BSD-3-Clauseを選択](native/licenses/zstd-1.5.7-LICENSE) |

Waypipeは同じarchive内のC版（MIT）だけを使用し、Rust版はbuildしない。
security-contextを無効にしているためlibwayland/scannerはlinkしない。
Android API34のlibcを使い、Termuxのprefix/ELFやlibandroid-spawnをAPKへcopyしない。

debug専用のSHM clientはwayland-client 0.31.14（MIT）を使う。
その他のRust依存は`Cargo.lock`へ固定する。全依存を対象とする配布notice監査はPhase6の受入項目。

## Gradle wrapper

`android/gradlew`、`android/gradlew.bat`、`android/gradle/wrapper/gradle-wrapper.jar`はGradle 9.4.1の公式配布物を使用する。スクリプトの著作権表示を保持し、jar内の`META-INF/LICENSE`にApache License 2.0本文が含まれる。

- [Gradle 9.4.1 source](https://github.com/gradle/gradle/tree/v9.4.1)
- [License](https://github.com/gradle/gradle/blob/v9.4.1/LICENSE)
- distribution SHA-256: `2ab2958f2a1e51120c326cad6f385153bb11ee93b3c216c5fccebfdfbb7ec6cb`
- wrapper jar SHA-256: `55243ef57851f12b070ad14f7f5bb8302daceeebc5bce5ece5fa6edb23e1145c`

## SDKと参考資料

Meta Spatial SDK、AndroidX/Compose等はGradleから取得する依存で、それぞれの利用条件が適用される。SDKのバイナリをこのrepositoryへ取り込まない。製品配布時のライセンス一覧・同梱noticeの監査は今後の受入項目である。

SDKの接続方法・版選定は[Meta公式samplesの固定commit](https://github.com/meta-quest/Meta-Spatial-SDK-Samples/tree/822f4d1ec967d4975ae8db386502b60cda5218c0)と公式文書を参照した。Termux APKは[公式release](https://github.com/termux/termux-app/releases/tag/v0.118.3)から端末へ別途導入し、repositoryには同梱しない。

## ソース公開とAPK配布の区別

ルートの[LICENSE](LICENSE)はEidolonの独自実装に対するMITライセンスであり、Meta Spatial SDK、AndroidX、Cargoの依存、第三者のfixtureやassetsを一括してMITにするものではありません。

GitHub Actionsからダウンロード可能なdebug APKにはMeta SDKを含むバイナリ依存が入っています。リポジトリのPublic化は、保存中のActions artifactを第三者に公開する可能性があるため、ReleasesでAPKを配布しない場合も再配布条件を確認する必要があります。

**未完了の項目:** Android/GradleとRust/Cargoの推移依存のライセンス・NOTICE棚卸し、実APKに含まれるMeta SDKの配布条件、`META-INF/LICENSE`除外後の通知の完全性、SDKに含まれるテスト証明書・鍵の用途確認。正式配布前に各項目を検証します。

[OSSライセンス・公開前レビュー（2026-11-12）](docs/development/release/oss-license-publication-review-20261112.md)に調査結果と判断基準を記録しています。

## APK内の配布通知（APK License Compliance）

ビルド時に`assets/licenses/eidolon/`へEidolon自身のMIT全文、Apache-2.0本文、Meta SDKの権利表示・規約リンク、MPL-2.0該当crateの版・source URL・SHA-256、既存の第三者通知を同梱します。Gradleで解決したvariant別runtime依存は`assets/licenses/android/runtime-modules.json`に記録し、未知のグループはCIのartifact公開前に拒否します。

これは**検査済みの通知の存在・一致を担保する仕組み**であって、Meta SDK、Gradle推移依存、全Cargo依存の個々のライセンスを法的に認定するものではありません。特に`META-INF/LICENSE`除外後のupstream NOTICEの完全性とAPK配布前の第三者素材監査は引き続き必要です。[APK License Complianceの実装・残件](docs/development/release/apk-license-compliance-20261112.md)を参照してください。

開発版の文字輪郭 PoC は Utatane Regular v1.2.1 の固定文字集合から生成した atlas を使います。字形の権利表示とライセンスは APK の `assets/terminal-outline/COPYRIGHT.txt` と `LICENSE.txt` に同梱します。[Utatane v1.2.1](https://github.com/nv-h/Utatane/releases/tag/Utatane_v1.2.1)

### Eidolon 専用端末

端末状態の実装には WezTerm の固定版を使用し、テキスト端末の送信と制御文字列処理にローカルの変更を適用しています。文字描画には FreeType と freetype-rs、同梱フォントには Utatane v1.2.1 と Symbols Nerd Font Mono v3.5.1 を使用しています。配布元の表示とライセンスは APK の `assets/licenses/terminal/` に同梱します。[WezTerm](https://github.com/wezterm/wezterm/tree/520c8a7daa3a112b63eb8ddf4f32c747c6f23167)・[FreeType](https://freetype.org/)・[Utatane](https://github.com/nv-h/Utatane/releases/tag/Utatane_v1.2.1)・[Nerd Fonts](https://github.com/ryanoasis/nerd-fonts/releases/tag/v3.5.1)
