package com.memento3d.orders.api.request;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OrderFeasibilityReviewRequest {

    @NotBlank(message = "Decision is required: FEASIBLE, REVISION_REQUESTED, REJECTED")
    private String decision;

    private String status;

    @Positive(message = "Giá báo phải lớn hơn 0")
    private BigDecimal finalQuotedPrice;

    @Positive(message = "Giá báo phải lớn hơn 0")
    private BigDecimal finalPrice;

    @Min(value = 1, message = "Số ngày sản xuất phải từ 1 đến 90")
    @Max(value = 90, message = "Số ngày sản xuất phải từ 1 đến 90")
    private Integer estimatedDays;

    private String notes;

    private String revisionGlbUrl;

    public String getEffectiveDecision() {
        if (decision != null && !decision.isBlank()) {
            return decision;
        }
        return status != null ? status : "FEASIBLE";
    }

    public BigDecimal getEffectiveFinalPrice() {
        if (finalQuotedPrice != null) {
            return finalQuotedPrice;
        }
        return finalPrice;
    }
}
