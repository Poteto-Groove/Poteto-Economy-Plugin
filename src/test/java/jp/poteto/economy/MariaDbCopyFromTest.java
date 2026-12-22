package jp.poteto.economy;

/** {@link CopyFromTest} with MariaDB as the target, as in {@code /eco migrate sqlite}. */
class MariaDbCopyFromTest extends CopyFromTest {
    @Override
    protected void resetTarget() throws Exception {
        MariaDbTestSupport.dropTables();
    }

    @Override
    protected EconomyStore openTarget() throws Exception {
        return MariaDbTestSupport.openStore(INITIAL);
    }
}
