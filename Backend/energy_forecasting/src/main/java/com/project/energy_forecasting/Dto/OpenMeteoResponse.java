package com.project.energy_forecasting.Dto;

import java.util.List;

public class OpenMeteoResponse {
        public HourlyData hourly;
        public static class HourlyData {
            public List<Float> temperature_2m;
            public List<Float> relative_humidity_2m;
        }
    }