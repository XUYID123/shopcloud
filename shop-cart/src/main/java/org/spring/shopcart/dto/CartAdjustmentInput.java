package org.spring.shopcart.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record CartAdjustmentInput(@NotNull @Min(-100) @Max(100) Integer delta,
                                  @NotNull @Size(min = 36, max = 36) String requestId) { }
