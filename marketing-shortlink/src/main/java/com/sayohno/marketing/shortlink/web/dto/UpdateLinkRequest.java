package com.sayohno.marketing.shortlink.web.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class UpdateLinkRequest {
    @Size(max = 2048)
    private String originUrl;
    private LocalDateTime validDate;
    @Min(0)
    @Max(1)
    private Integer enableStatus;
}
