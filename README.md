# PotetoEconomy (MVP)

PotetoServer（経済サーバー、本番予定: CT302 / テスト予定: CT301）の核となる経済Plugin。

- 対応: Paper / Purpur 26.3、Java 25（paper-api 26.3.build.277-stable でコンパイル）
- 口座（UUID基準、オフライン送金可）、初期残高、`/balance` `/pay` `/baltop` `/history`
- 管理者: `/eco give|take|set|reset`
- 金額は最小単位の整数で管理（浮動小数点誤差なし）。全入出金を台帳（ledger）に記録し、送金は原子的
- ストレージ: SQLite（`plugins/PotetoEconomy/economy.db`、WALモード）
- 他Plugin向けAPI: `EconomyApi` を Bukkit ServicesManager に登録（引き出し・送金は「確認と変更」が一度に行われ、足りないときは何も動かない。`...Async` 版もあり）
- DBの読み書きはサーバーのメインスレッドではなく専用スレッド（`PotetoEconomy-DB`）で行い、返事のメッセージだけメインスレッドで送る
- 設定: `config.yml`（通貨名・記号・小数桁・初期残高・最低送金額）

## プレイヤー名の扱い

`/pay` `/balance <player>` `/eco` で名前を指定したときは、次の順で口座を探す。

1. その名前でいまオンラインのプレイヤー
2. その名前で最後にログインした口座（名前は大文字小文字を区別しない）

改名した人の古い名前を別の人が取ってログインすると、古い名前は新しい持ち主の口座を指すようになる
（以前は同じ名前の口座が2つでき、どちらに送金されるか決まっていなかった）。
旧バージョンのDBに同じ名前の口座がすでに2つある場合は、どちらかが一度ログインするまで
「同じ名前の口座が複数あります」と表示して何もしない。

## 権限

| コマンド | 権限 | 既定 |
|---|---|---|
| `/balance` | `potetoeconomy.balance` | 全員 |
| `/balance <player>` | `potetoeconomy.balance.others` | OP |
| `/pay` | `potetoeconomy.pay` | 全員 |
| `/baltop` | `potetoeconomy.baltop` | 全員 |
| `/history` | `potetoeconomy.history` | 全員 |
| `/eco` | `potetoeconomy.admin` | OP |

## ビルド

JDK 25 が必要。

```
./gradlew build
```

`build/libs/poteto-economy-0.1.0.jar` ができる。テスト（`src/test`、口座・送金・名前の扱い）も一緒に走る。
GitHub Actions（`.github/workflows/build.yml`）が push と PR ごとに同じビルドとテストを行い、jar を成果物として残す。
SQLite のドライバはサーバー側に入っているものを使う（テストだけ `sqlite-jdbc` を持ち込む）。

## 未実装（次段階）

- VaultUnlocked への経済プロバイダ登録
- EssentialsX 残高からの移行
- 銀行・ショップ・仕事・税金などの上位モジュール
- 複数サーバー共有時の MariaDB 対応（ストレージ層は分離済み）
