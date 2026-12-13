package com.Anagh_Goel.gatekeeper.management.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class HealthService {

    private final JdbcTemplate jdbcTemplate;

    public String gethealth()
    {
        String status="DOWN";
        try{
            Integer result= jdbcTemplate.queryForObject("SELECT 1",Integer.class);

            if(Integer.valueOf(1).equals(result))
            {
                status="UP";
            }
        }
        catch (Exception e)
        {
            System.out.println("MySQL Health Check failed "+ e.getMessage());
        }
        return status;
    }
}
