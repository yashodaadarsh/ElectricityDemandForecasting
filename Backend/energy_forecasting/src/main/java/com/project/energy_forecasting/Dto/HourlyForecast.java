package com.project.energy_forecasting.Dto;

public class HourlyForecast {
        public int hour;
        public float predictedTemp;
        public float predictedHumidity;
        public float predictedDemand;

        public HourlyForecast(int hour, float temp, float hum, float demand) {
            this.hour = hour;
            this.predictedTemp = temp;
            this.predictedHumidity = hum;
            this.predictedDemand = demand;
        }
    }