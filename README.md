# PotetoEconomy (MVP)

[![Build](https://github.com/Poteto-Groove/Poteto-Economy-Plugin/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/Poteto-Groove/Poteto-Economy-Plugin/actions/workflows/build.yml)

PotetoServer（経済サーバー、本番予定: CT302 / テスト予定: CT301）の核となる経済Plugin。

- 対応: Paper / Purpur 26.3、Java 25（paper-api 26.3.build.277-stable でコンパイル）
- 口座（UUID基準、オフライン送金可）、初期残高、`/balance` `/pay` `/baltop` `/history`
- 管理者: `/eco give|take|set|reset`、`/eco import essentials [confirm]`（EssentialsX からの移行）、`/eco migrate sqlite [confirm]`（SQLite から MariaDB への移行）
- Vault / VaultUnlocked の経済プロバイダとして登録（Vault 対応のショップ・仕事・土地保護などがそのまま使える）
- プレイヤー以外の口座（資金プール・事業用Walletなど）、複数の口座への一括送金と比率での分配
- お金が動いたときの Bukkit イベント `EconomyTransactionEvent`
- 全コマンドの Tab 補完
- 金額は最小単位の整数で管理（浮動小数点誤差なし）。全入出金を台帳（ledger）に記録し、送金は原子的
- ストレージ: SQLite（既定、`plugins/PotetoEconomy/economy.db`、WALモード）または MariaDB（複数サーバーで共有）
- 他Plugin向けAPI: `EconomyApi` を Bukkit ServicesManager に登録（引き出し・送金は「確認と変更」が一度に行われ、足りないときは何も動かない。`...Async` 版もあり）
- DBの読み書きはサーバーのメインスレッドではなく専用スレッド（`PotetoEconomy-DB`）で行い、返事のメッセージだけメインスレッドで送る
- 設定: `config.yml`（通貨名・記号・小数桁・初期残高・最低送金額・保存先）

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
| `/eco`（`/eco import` を含む） | `potetoeconomy.admin` | OP |

Tab 補完も権限に合わせて出し分ける（`/eco` は管理者だけ、`/balance` の名前は他人の残高を見られる人だけ）。

## Vault / VaultUnlocked

Vault か VaultUnlocked が入っていれば、起動時に経済プロバイダとして登録する（`config.yml` の `vault.enabled` で止められる）。
他の経済プラグイン（EssentialsX など）より優先されるよう、既定の優先度は `High`（`vault.priority`）。
プラグインの読み込み中（`onLoad`）に登録するので、Vault を使う側のプラグインが先に有効になっても見つけられる。

- ワールドは区別しない（口座の残高は1つ）
- Vault の金額（小数）は最小単位に四捨五入する。0 の入出金は何もせず成功を返す
- 名前で指定された場合はコマンドと同じ規則で探す（同じ名前の口座が複数あれば見つからない扱い）
- 口座の無いプレイヤーへの入金は、初期残高つきで口座を作ってから入金する
- Vault の「銀行」は事業用口座（キー `bank:<小文字の名前>`）。作った人が持ち主で、メンバーは持ち主だけ。残高が 0 のときだけ削除できる
- 台帳の種類は `WITHDRAW` / `DEPOSIT` / `BANK_WITHDRAW` / `BANK_DEPOSIT`、理由は `vault`

VaultUnlocked 独自の新しい API（`net.milkbowl.vault2`）にはまだ対応していない。従来の Vault API で登録している。

## 他プラグイン向け API

`EconomyApi` を ServicesManager から取る。金額はすべて最小単位の整数（`api.money()` で表示用に整形できる）。

```java
EconomyApi api = Bukkit.getServicesManager().load(EconomyApi.class);

// プレイヤー以外の口座。同じキーで呼べば同じ口座が返る（無ければ残高0で作る）
UUID pool = api.openAccount("fund_pool", AccountKind.SYSTEM, "資金プール", null);
UUID shop = api.openAccount("shop:" + owner, AccountKind.BUSINESS, "パン屋", owner);

// 比率で分ける（端数は合計が必ず元の額になるように配る）
Map<UUID, Long> parts = api.split(10_000, Map.of(pool, 30L, shop, 70L));

// 一括送金。全員分まとめて成功するか、何も動かないかのどちらか
boolean ok = api.transferMany(payer, parts, "TAX_SPLIT", "売上の分配");
```

- 口座の種類: `PLAYER`（プレイヤー）、`SYSTEM`（資金プールなどサーバーの口座）、`BUSINESS`（事業用Wallet）
- プレイヤー以外の口座は `/baltop` と名前検索に出ない
- `closeAccount` は残高 0 のプレイヤー以外の口座だけ閉じられる（台帳は残る）
- DB を触るのでメインスレッドでは `...Async` 版を使う（`transferManyAsync` もある）

### イベント

お金が動いて保存されたあと、次のティックにメインスレッドで `EconomyTransactionEvent` が飛ぶ（キャンセル不可）。
1回の操作（送金・一括送金・入出金・管理者操作）につき1回で、動いた口座ごとの変化（`BalanceChange`: 口座・増減・その後の残高・種類・相手）を持つ。
ID は台帳の `tx_id` と同じなので、台帳の行と突き合わせられる。

```java
@EventHandler
public void onMoney(EconomyTransactionEvent e) {
    if (e.involves(pool)) { /* スコアボード更新など */ }
}
```

## EssentialsX からの移行

管理者が1回だけ使う想定。EssentialsX の `plugins/Essentials/userdata/*.yml` の残高を読み込む。

1. EssentialsX の経済機能を止めるか、PotetoEconomy の Vault 優先度が上になっていることを確認する
2. `/eco import essentials` で中身を確認する（まだ何も変えない）。作る口座・置き換える口座の数と合計が出る
3. `/eco import essentials confirm` で取り込む

- こちらにまだ口座が無い人は、その残高で口座を作る
- こちらで初期残高のまま何もしていない人は、初期残高を Essentials の残高に置き換える
- こちらですでに取引がある人は触らない（件数を表示するので、必要なら `/eco set` で直す）
- 一度取り込んだ人は二度と取り込まない（何回実行しても同じ結果）
- マイナス残高は 0、小数点以下の桁が多い分は切り捨て（お金が増えることはない）。NPC 口座は飛ばす
- 台帳の種類は `IMPORT_ESSENTIALS`

## 保存先（SQLite / MariaDB）

`config.yml` の `storage.type` で選ぶ。変えたら再起動する。

- `sqlite`（既定）: サーバーごとに `plugins/PotetoEconomy/economy.db`。今まで通り
- `mariadb`: `storage.mariadb` の MariaDB を使う。同じ DB を指したサーバー同士（lobby / world / resource など）で口座と残高を共有する

```yaml
storage:
  type: mariadb
  mariadb:
    host: 192.168.x.x     # 共有 DB の CT
    port: 3306
    database: poteto_economy
    username: economy
    password: "..."
    pool-size: 4          # 1サーバーあたりの接続数
    options: ""           # JDBC URL に付ける追加設定
```

- 残高はメモリに持たず、毎回 DB を読む（DB が正）。あるサーバーで動いたお金は、ほかのサーバーでもすぐその額で見える
- 送金・引き出しは、関係する口座の行をロックしてから確認と変更を1つのトランザクションで行う。2台が同時に同じお金を使っても、残高がマイナスになったり二重に使えたりしない。ロックは口座の UUID 順に取るので互いに待ち合わない。DB がデッドロックで取り消した場合は自動でやり直す（4回まで試す）
- `EconomyTransactionEvent` はそのお金を動かしたサーバーでだけ飛ぶ（ほかのサーバーの変化は飛ばない）
- 接続プールは HikariCP、ドライバは MariaDB Connector/J。どちらも jar に同梱し、`jp.poteto.economy.lib` に名前を付け替えてあるので、ほかのプラグインの同じライブラリとぶつからない
- DB とユーザーは先に作っておく（テーブルは初回起動時にプラグインが作る）。必要な権限は、その DB に対する CREATE / SELECT / INSERT / UPDATE / DELETE
- 確認しているのは MariaDB（テストは 11.8）。MySQL は試していない

### SQLite から MariaDB への移行

今の `economy.db` の口座と台帳を全部 MariaDB にコピーする。管理者が1回だけ使う想定。

1. `storage.type: mariadb` にして、プレイヤーが入れない状態（ホワイトリストなど）で起動する
2. `/eco migrate sqlite` で件数を確認する（まだ何も変えない）
3. `/eco migrate sqlite confirm` でコピーする

- 移行先に口座や台帳がすでにあるときはコピーしない（先にプレイヤーが入ると口座ができてしまうので、入る前に行う）
- 1つの DB に移行できるのは1回だけ。2回目は「移行済み」と出て何もしない（別のサーバーの `economy.db` を足し合わせることはできない）
- コピーは全部か何もしないかのどちらか。途中で失敗したら何も残らない
- 元の `economy.db` は消さない
- 台帳は元の順番・日時・取引 ID のまま入る。コピーでイベントは飛ばない

## ビルド

JDK 25 が必要。

```
./gradlew build
```

`build/libs/poteto-economy-0.1.0.jar`（HikariCP と MariaDB ドライバ入り。サーバーに入れるのはこれ）ができる。
`-plain` の付いた jar はライブラリなしなので使わない。
テスト（`src/test`、口座・送金・名前の扱い・分配・Vault・移行・補完）も一緒に走る。
口座と送金のテストは SQLite と MariaDB の両方で走り、MariaDB は Testcontainers で Docker のコンテナを立てる。
複数サーバーが同じ DB で同時に送金しても合計が合うかのテストもある。
Docker が無いと手元では MariaDB のテストを飛ばし、CI（環境変数 `CI` がある）では失敗にする。
GitHub Actions（`.github/workflows/build.yml`）が push と PR ごとに同じビルドとテストを行い、jar を成果物として残す。
SQLite のドライバはサーバー側に入っているものを使う（テストだけ `sqlite-jdbc` を持ち込む）。

## 未実装（次段階）

- VaultUnlocked 独自 API（vault2）への対応
- 設計図（Economy-Plugin-Flow）の仕組み: 2つの通貨、資金プールの入金元、30/70 の分配、道路公団など（土台の口座と分配はある）
- 銀行・ショップ・仕事・税金などの上位モジュール
- 実際のサーバーと共有 DB での動作確認
