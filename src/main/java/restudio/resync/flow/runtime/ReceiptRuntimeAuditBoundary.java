package restudio.resync.flow.runtime;

import java.util.Objects;

public final class ReceiptRuntimeAuditBoundary implements RuntimeAuditBoundary {
    private final DurableRuntimeReceiptStore receipts;

    public ReceiptRuntimeAuditBoundary(DurableRuntimeReceiptStore receipts) {
        this.receipts = Objects.requireNonNull(receipts, "Runtime Audit Receipts Are Required");
    }

    public boolean available() {
        return receipts.available();
    }

    public record PreparedAvailability(ReceiptRuntimeAuditBoundary owner,
                                       DurableRuntimeReceiptStore.Observation observation, boolean available) {
    }

    public PreparedAvailability prepareAvailability() {
        DurableRuntimeReceiptStore.Observation before = receipts.observation();
        boolean available = receipts.available();
        return new PreparedAvailability(this, before, available && receipts.isCurrent(before));
    }

    public boolean isCurrent(PreparedAvailability prepared) {
        return prepared != null && prepared.owner() == this && receipts.isCurrent(prepared.observation());
    }

    @Override
    public boolean available(RuntimeSemantics.Audit audit) {
        return audit == null || audit == RuntimeSemantics.Audit.NONE || receipts.available();
    }

    @Override
    public void record(RuntimeLeaseInput.AuditEvent event) {
        receipts.requireCommittedAudit(event);
    }
}
