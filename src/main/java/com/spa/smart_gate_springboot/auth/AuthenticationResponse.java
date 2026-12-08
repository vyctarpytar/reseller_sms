package com.spa.smart_gate_springboot.auth;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class AuthenticationResponse {

  @JsonProperty("access_token")
  private String accessToken;
  @JsonProperty("refresh_token")
  private String refreshToken;

  private boolean success ;

  /** Why a login was refused, as {@code {"message": "..."}} — the login page toasts {@code messages.message}. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private java.util.Map<String, String> messages;
}
