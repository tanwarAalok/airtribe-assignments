package com.airtribe.walletledger.ledger;

import java.sql.SQLException;

public final class Pg {
    private Pg() {}

    /** SQLSTATE 55P03 lock_not_available: raised by NOWAIT and by lock_timeout. Spring maps it inconsistently, so check the cause. */
    public static boolean lockNotAvailable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException s && "55P03".equals(s.getSQLState())) return true;
        }
        return false;
    }
}
