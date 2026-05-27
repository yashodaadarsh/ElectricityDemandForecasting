package com.project.energy_forecasting.Dto;

import java.util.List;

public class DynamicSeed {
        public List<Float> temp;
        public List<Float> hum;
        public List<Float> demand;
        public DynamicSeed(List<Float> temp, List<Float> hum, List<Float> demand) {
            this.temp = temp; this.hum = hum; this.demand = demand;
        }
    }