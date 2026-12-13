package com.Anagh_Goel.gatekeeper.management.controller;

import com.Anagh_Goel.gatekeeper.management.dto.responseDto.HealthResponse;
import com.Anagh_Goel.gatekeeper.management.service.HealthService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

@RestController
@RequestMapping("/health")
public class HealthController {

    private HealthService healthService;

    public HealthController(HealthService healthService)
    {
        this.healthService=healthService;
    }

    @GetMapping
    public ResponseEntity<HealthResponse> health()
    {
        String dbStatus=healthService.gethealth();
        return ResponseEntity.ok(new HealthResponse("UP",dbStatus, LocalDateTime.now())) ;
    }
}
