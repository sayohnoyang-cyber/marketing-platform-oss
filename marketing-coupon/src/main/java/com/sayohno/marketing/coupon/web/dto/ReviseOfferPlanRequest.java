package com.sayohno.marketing.coupon.web.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class ReviseOfferPlanRequest {
    @Size(max = 256)
    private String title;
    private LocalDateTime usableFrom;
    private LocalDateTime usableUntil;
    @Size(max = 2000)
    private String claimPolicy;
    @Size(max = 2000)
    private String benefitPolicy;
}
