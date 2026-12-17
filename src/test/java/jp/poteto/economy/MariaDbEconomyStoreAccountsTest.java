package jp.poteto.economy;

/** Runs every {@link EconomyStoreAccountsTest} case against MariaDB. */
class MariaDbEconomyStoreAccountsTest extends EconomyStoreAccountsTest {
    @Override
    protected void resetBackend() throws Exception {
        MariaDbTestSupport.dropTables();
    }

    @Override
    protected EconomyStore openStore() throws Exception {
        return MariaDbTestSupport.openStore(INITIAL);
    }

    @Override
    protected boolean sqlite() {
        return false;
    }
}
