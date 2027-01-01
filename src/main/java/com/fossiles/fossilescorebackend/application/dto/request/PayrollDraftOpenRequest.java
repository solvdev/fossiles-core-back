package com.fossiles.fossilescorebackend.application.dto.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class PayrollDraftOpenRequest {
    @NotBlank(message = "Ingrese su contraseña.")
    @Size(max = 2048)
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String encryptedPassword;
}
