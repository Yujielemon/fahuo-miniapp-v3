package com.jiejie.fahuo.app.integration;

import org.junit.jupiter.api.Test;
import java.sql.SQLException;
import java.util.concurrent.ExecutionException;
import static org.junit.jupiter.api.Assertions.*;

class MysqlLockDiagnosticsTest {
    @Test void unwrapsMysqlError(){
        SQLException outer=new SQLException("hidden","HY000",0);
        outer.setNextException(new SQLException("hidden","40001",1213));
        assertTrue(MysqlLockDiagnostics.hasCode(new ExecutionException(outer),1213));
        assertFalse(MysqlLockDiagnostics.hasCode(outer,1205));
    }

    @Test void retainsGraphMetadataWithoutRawValues(){
        String status="""
                LATEST DETECTED DEADLOCK
                *** (1) TRANSACTION:
                TRANSACTION 41, ACTIVE 1 sec starting index read
                MySQL thread id 72, OS thread handle 123, query id 55 user secret-host
                SELECT * FROM sales_order WHERE order_no='SECRET-ORDER'
                *** (1) HOLDS THE LOCK(S):
                RECORD LOCKS space id 1 page no 2 n bits 72 index PRIMARY of table \u0060fahuo_test\u0060.\u0060sales_order\u0060 trx id 41 lock_mode X locks rec but not gap
                Record lock, heap no 3 PHYSICAL RECORD: n_fields 4
                0: len 8; hex 736563726574; asc SECRET-RECORD;;
                *** (2) WAITING FOR THIS LOCK TO BE GRANTED:
                RECORD LOCKS space id 1 page no 2 n bits 72 index PRIMARY of table \u0060fahuo_test\u0060.\u0060sales_order\u0060 trx id 42 lock_mode X waiting
                *** WE ROLL BACK TRANSACTION (2)
                TRANSACTIONS
                """;
        String graph=MysqlLockDiagnostics.graph(status,"fahuo_test",sql->"SELECT * FROM sales_order WHERE order_no = ?");
        assertTrue(graph.contains("index=PRIMARY table=sales_order"));
        assertTrue(graph.contains("mode=X waiting"));
        assertTrue(graph.contains("WE ROLL BACK TRANSACTION (2)"));
        assertTrue(graph.contains("statement_digest=SELECT"));
        assertFalse(graph.contains("SECRET"));assertFalse(graph.contains("secret-host"));assertFalse(graph.contains("PHYSICAL RECORD"));
    }

    @Test void rejectsUnsafeText(){
        assertEquals("[omitted]",MysqlLockDiagnostics.safeDigest("SELECT 'secret'"));
        assertEquals("[omitted]",MysqlLockDiagnostics.safeDigest("SELECT \"secret\""));
        assertEquals("SELECT ? FROM t",MysqlLockDiagnostics.safeDigest("SELECT 123 FROM t"));
        assertEquals("[omitted]",MysqlLockDiagnostics.metadata("user@example.test"));
    }
}
