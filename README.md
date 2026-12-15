# PotetoEconomy (MVP)

PotetoServer（経済サーバー、本番予定: CT302 / テスト予定: CT301）の核となる経済Plugin。

- 対応: Paper / Purpur 26.3、Java 25（paper-api 26.3.build.277-stable でコンパイル）
- 口座（UUID基準、オフライン送金可）、初期残高、`/balance` `/pay` `/baltop` `/history`
- 管理者: `/eco give|take|set|reset`
- 金額は最小単位の整数で管理（浮動小数点誤差なし）。全入出金を台帳（ledger）に記録し、送金は原子的
- ストレージ: SQLite（`plugins/PotetoEconomy/economy.db`、WALモード）
- 他Plugin向けAPI: `EconomyApi` を Bukkit ServicesManager に登録
- 設定: `config.yml`（通貨名・記号・小数桁・初期残高・最低送金額）

## ビルド

通常は `./gradlew build`（Gradle 9.2 / Java 25 toolchain）。
ガボンのVMではメモリ逼迫でGradleデーモンが起動できなかったため、MVP jarは
`libs/` の paper-api 等をクラスパスに javac で直接コンパイルして作成した
（`build/libs/poteto-economy-0.1.0.jar`）。ソースはGradleプロジェクト構成のまま。

## 未実装（次段階）

- VaultUnlocked への経済プロバイダ登録
- EssentialsX 残高からの移行
- 銀行・ショップ・仕事・税金などの上位モジュール
- 複数サーバー共有時の MariaDB 対応（ストレージ層は分離済み）
