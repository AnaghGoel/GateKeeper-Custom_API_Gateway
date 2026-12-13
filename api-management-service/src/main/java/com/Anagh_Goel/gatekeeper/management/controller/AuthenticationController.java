package com.Anagh_Goel.gatekeeper.management.controller;


import com.Anagh_Goel.gatekeeper.management.dto.requestDto.LoginRequest;
import com.Anagh_Goel.gatekeeper.management.dto.responseDto.LoginResponse;
import com.Anagh_Goel.gatekeeper.management.service.AuthenticationService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthenticationController {

    private final AuthenticationService authenticationService;

    public AuthenticationController(AuthenticationService authenticationService)
    {
        this.authenticationService=authenticationService;
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginRequest loginRequest)
    {
        System.out.println("AuthenticationController reached");
        return ResponseEntity.ok(authenticationService.login(loginRequest));
    }
}
