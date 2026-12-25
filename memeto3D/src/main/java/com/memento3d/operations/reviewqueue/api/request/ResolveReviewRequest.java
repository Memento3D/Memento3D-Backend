package com.memento3d.operations.reviewqueue.api.request;

import com.memento3d.operations.reviewqueue.domain.model.ReviewStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Decision payload for Manual Review Item")
public class ResolveReviewRequest {

    @NotNull(message = "Decision status is required")
    @Schema(description = "Final decision: APPROVED, REJECTED, or ESCALATED", example = "APPROVED")
    private ReviewStatus status;

    @Schema(description = "Notes explaining rationale behind the manual decision", example = "Verified lighting is acceptable and geometry is clean.")
    private String reviewerNotes;

    @Size(max = 100, message = "Refund reference must be at most 100 characters")
    @Schema(description = "Refund code from the payment gateway. Only used when approving a REFUND review; the refund itself must already have been made on the gateway's portal.", example = "14589231")
    private String refundReference;
}
