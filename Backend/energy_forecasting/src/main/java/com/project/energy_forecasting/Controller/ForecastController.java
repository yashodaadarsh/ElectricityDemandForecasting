package com.project.energy_forecasting.Controller;

import com.project.energy_forecasting.Dto.HourlyForecast;
import com.project.energy_forecasting.Service.DemandForecastingService;
import ml.dmlc.xgboost4j.java.XGBoostError;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/v1/forecast")
@CrossOrigin(origins = "*") // Allows your frontend (React/Angular/Vue) to call this API without CORS errors
public class ForecastController {

    @Autowired
    private DemandForecastingService demandForecastingService;

    /**
     * Endpoint to get the 24-hour demand and weather forecast for a specific date.
     * Example usage: GET /api/v1/forecast/demand?date=2026-05-28
     *
     * @param targetDate The date to forecast, formatted as YYYY-MM-DD
     * @return 24-hour forecast array or error message
     */
    @GetMapping("/demand")
    public ResponseEntity<?> getHourlyDemandForecast(
            @RequestParam(name = "date") 
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate targetDate) {
        
        try {
            System.out.println("Received forecast request for date: " + targetDate);
            
            // Call your robust service which handles dynamic seeds, Open-Meteo APIs, and ML predictions
            List<HourlyForecast> forecast =
                    demandForecastingService.predictForDate(targetDate);
            
            // Return 200 OK with the JSON payload
            return ResponseEntity.ok(forecast);
            
        } catch (XGBoostError e) {
            System.err.println("XGBoost Error: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body("Machine Learning Model Error: " + e.getMessage());
                    
        } catch (Exception e) {
            System.err.println("Unexpected Error: " + e.getMessage());
            e.printStackTrace();
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body("An error occurred while generating the forecast: " + e.getMessage());
        }
    }
}