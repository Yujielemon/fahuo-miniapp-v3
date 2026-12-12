package com.jiejie.fahuo.app.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackageWaybillPolicyTest {

    @Test
    void pendingManualPrintDoesNotBlockCancellingAnUnprintedLabel() {
        assertFalse(PackageWaybillService.printStateBlocksCancellation("IMAGE", "PENDING"));
        assertFalse(PackageWaybillService.printStateBlocksCancellation("HTML", "PENDING"));
        assertFalse(PackageWaybillService.printStateBlocksCancellation("NON", "PENDING"));
    }

    @Test
    void pendingProviderPrintBlocksCancellationUntilCallback() {
        assertTrue(PackageWaybillService.printStateBlocksCancellation("CLOUD", "PENDING"));
        assertTrue(PackageWaybillService.printStateBlocksCancellation("ORDERFIRST", "PENDING"));
    }

    @Test
    void unknownPrintResultAlwaysBlocksCancellation() {
        assertTrue(PackageWaybillService.printStateBlocksCancellation("IMAGE", "UNKNOWN"));
        assertTrue(PackageWaybillService.printStateBlocksCancellation("CLOUD", "UNKNOWN"));
    }

    @Test
    void terminalPrintResultsDoNotBlockCancellation() {
        assertFalse(PackageWaybillService.printStateBlocksCancellation("IMAGE", "SUCCESS"));
        assertFalse(PackageWaybillService.printStateBlocksCancellation("CLOUD", "FAILED"));
        assertFalse(PackageWaybillService.printStateBlocksCancellation("NON", null));
    }
}
