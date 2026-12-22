package jp.poteto.economy;

/** Runs every {@link EconomyStoreTest} case against MariaDB. */
class MariaDbEconomyStoreTest extends EconomyStoreTest {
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
