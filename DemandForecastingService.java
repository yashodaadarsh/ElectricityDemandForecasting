package com.project.energy_forecasting.Service;

import com.project.energy_forecasting.Dto.DynamicSeed;
import com.project.energy_forecasting.Dto.HourlyForecast;
import com.project.energy_forecasting.Dto.OpenMeteoResponse;
import jakarta.annotation.PostConstruct;
import ml.dmlc.xgboost4j.java.Booster;
import ml.dmlc.xgboost4j.java.DMatrix;
import ml.dmlc.xgboost4j.java.XGBoost;
import ml.dmlc.xgboost4j.java.XGBoostError;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class DemandForecastingService {

    private Booster tempModel;
    private Booster humidityModel;
    private Booster demandModel;

    @Autowired
    private RestTemplate restTemplate;

    private static final double[][] SOUTH_CITIES = {
            {17.3850, 78.4867}, // Hyderabad
            {12.9716, 77.5946}, // Bengaluru
            {13.0827, 80.2707}, // Chennai
            {9.9312, 76.2673},  // Kochi
            {17.6868, 83.2185}  // Visakhapatnam
    };

    // Stores the exact historical dates
    private Map<String, Float> historicalDemandDb = new HashMap<>();

    // NEW: Stores the average demand for a specific Month-Hour (Key format: "M-H")
    private Map<String, Float> monthlyHourlyAverages = new HashMap<>();

    @PostConstruct
    public void init() throws Exception {
        // Use ClassPathResource to read from INSIDE the packaged .jar file!
        this.tempModel = XGBoost.loadModel(new ClassPathResource("models/weather_temperature_2m.json").getInputStream());
        this.humidityModel = XGBoost.loadModel(new ClassPathResource("models/weather_humidity.json").getInputStream());
        this.demandModel = XGBoost.loadModel(new ClassPathResource("models/xgb_demand_model.json").getInputStream());

        loadFullHistoricalData("models/souther_weather_avg_and_demand_2019_2024.csv");
    }

    private void loadFullHistoricalData(String resourcePath) throws Exception {
        ClassPathResource resource = new ClassPathResource(resourcePath);

        // Track sums and counts to calculate averages dynamically
        Map<String, Float> sumMap = new HashMap<>();
        Map<String, Integer> countMap = new HashMap<>();
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

        try (BufferedReader br = new BufferedReader(new InputStreamReader(resource.getInputStream()))) {
            String line;
            boolean isHeader = true;
            while ((line = br.readLine()) != null) {
                if (isHeader) { isHeader = false; continue; }
                String[] values = line.split(",");

                String dateStr = values[0];
                float demand = Float.parseFloat(values[5]); // Column 6 is demand_mw

                // 1. Store exact historical demand
                historicalDemandDb.put(dateStr, demand);

                // 2. Aggregate for Month-Hour Average
                LocalDateTime dt = LocalDateTime.parse(dateStr, formatter);
                String monthHourKey = dt.getMonthValue() + "-" + dt.getHour();

                sumMap.put(monthHourKey, sumMap.getOrDefault(monthHourKey, 0f) + demand);
                countMap.put(monthHourKey, countMap.getOrDefault(monthHourKey, 0) + 1);
            }
        }

        // Finalize averages
        for (String key : sumMap.keySet()) {
            float average = sumMap.get(key) / countMap.get(key);
            monthlyHourlyAverages.put(key, average);
        }

        System.out.println("Historical DB loaded with " + historicalDemandDb.size() + " records.");
        System.out.println("Calculated historical averages for " + monthlyHourlyAverages.size() + " Month-Hour combinations.");
    }

    /**
     * Dynamically builds the 48-hour seed for lag features.
     * Uses the Archive API. If the target is in the future, steps back to a valid past year.
     */
    private DynamicSeed buildDynamicSeed(LocalDate targetDate) {
        List<Float> seedTemp = new ArrayList<>();
        List<Float> seedHum = new ArrayList<>();
        List<Float> seedDemand = new ArrayList<>();

        // Start with the 48 hours immediately preceding the target date
        LocalDate proxyStartDate = targetDate.minusDays(2);
        LocalDate proxyEndDate = targetDate.minusDays(1);

        LocalDate safeArchiveLimit = LocalDate.now().minusDays(5);
        LocalDate maxCsvDate = LocalDate.of(2025, 12, 31);
        LocalDate safeLimit = safeArchiveLimit.isBefore(maxCsvDate) ? safeArchiveLimit : maxCsvDate;

        // Loop back by 52 weeks until proxy dates land in a safe past
        while (proxyEndDate.isAfter(safeLimit)) {
            proxyStartDate = proxyStartDate.minusDays(364);
            proxyEndDate = proxyEndDate.minusDays(364);
        }

        // Fetch 48-hour Lag Features via ARCHIVE API

        OpenMeteoResponse.Hourly pastWeather =
                aggregateWeather(
                        "archive",
                        proxyStartDate,
                        proxyEndDate
                );

        // Fetch 48-hour Demand Lag Features from Local CSV
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

        for (int day = 0; day < 2; day++) {
            LocalDate currentProxyDay = proxyStartDate.plusDays(day);
            for (int h = 0; h < 24; h++) {
                seedTemp.add(pastWeather.temperature_2m.get((day * 24) + h));
                seedHum.add(pastWeather.relative_humidity_2m.get((day * 24) + h));

                String lookupKey = currentProxyDay.atTime(h, 0).format(formatter);

                // NEW: Try exact date -> Try Month-Hour Average -> Fallback to 3500.0f
                if (historicalDemandDb.containsKey(lookupKey)) {
                    seedDemand.add(historicalDemandDb.get(lookupKey));
                } else {
                    String avgKey = currentProxyDay.getMonthValue() + "-" + h;
                    seedDemand.add(monthlyHourlyAverages.getOrDefault(avgKey, 3500.0f));
                }
            }
        }

        return new DynamicSeed(seedTemp, seedHum, seedDemand);
    }


    private OpenMeteoResponse.Hourly aggregateWeather(
            String apiType,
            LocalDate startDate,
            LocalDate endDate
    ) {

        List<Float> avgTemp = new ArrayList<>();
        List<Float> avgHumidity = new ArrayList<>();

        boolean initialized = false;

        for (double[] city : SOUTH_CITIES) {

            double lat = city[0];
            double lon = city[1];

            String url;

            if (apiType.equals("forecast")) {

                url = String.format(
                        "https://api.open-meteo.com/v1/forecast" +
                                "?latitude=%f" +
                                "&longitude=%f" +
                                "&hourly=temperature_2m,relative_humidity_2m" +
                                "&start_date=%s" +
                                "&end_date=%s",
                        lat,
                        lon,
                        startDate.toString(),
                        endDate.toString()
                );

            } else {

                url = String.format(
                        "https://archive-api.open-meteo.com/v1/archive" +
                                "?latitude=%f" +
                                "&longitude=%f" +
                                "&hourly=temperature_2m,relative_humidity_2m" +
                                "&start_date=%s" +
                                "&end_date=%s",
                        lat,
                        lon,
                        startDate.toString(),
                        endDate.toString()
                );
            }

            OpenMeteoResponse response =
                    restTemplate.getForObject(
                            url,
                            OpenMeteoResponse.class
                    );

            List<Float> cityTemp =
                    response.hourly.temperature_2m;

            List<Float> cityHumidity =
                    response.hourly.relative_humidity_2m;

            if (!initialized) {

                for (int i = 0; i < cityTemp.size(); i++) {
                    avgTemp.add(0f);
                    avgHumidity.add(0f);
                }

                initialized = true;
            }

            for (int i = 0; i < cityTemp.size(); i++) {

                avgTemp.set(
                        i,
                        avgTemp.get(i) + cityTemp.get(i)
                );

                avgHumidity.set(
                        i,
                        avgHumidity.get(i) + cityHumidity.get(i)
                );
            }
        }

        for (int i = 0; i < avgTemp.size(); i++) {

            avgTemp.set(
                    i,
                    avgTemp.get(i) / SOUTH_CITIES.length
            );

            avgHumidity.set(
                    i,
                    avgHumidity.get(i) / SOUTH_CITIES.length
            );
        }

        OpenMeteoResponse.Hourly hourly =
                new OpenMeteoResponse.Hourly();

        hourly.temperature_2m = avgTemp;
        hourly.relative_humidity_2m = avgHumidity;

        return hourly;
    }

    public List<HourlyForecast> predictForDate(LocalDate targetDate) throws XGBoostError {

        // --- 1. GET LAG FEATURES (Always from the past) ---
        DynamicSeed dynamicSeed = buildDynamicSeed(targetDate);

        List<Float> rollingTemp = new ArrayList<>(dynamicSeed.temp);
        List<Float> rollingHum = new ArrayList<>(dynamicSeed.hum);
        List<Float> rollingDemand = new ArrayList<>(dynamicSeed.demand);

        List<HourlyForecast> dailyForecast = new ArrayList<>();

        // --- 2. DETERMINE TARGET WEATHER STRATEGY (Past vs <16 days vs ML) ---
        LocalDate today = LocalDate.now();
        long daysBetween = ChronoUnit.DAYS.between(today, targetDate);

        boolean isPast = daysBetween < 0;
        boolean useForecastApi = (daysBetween >= 0 && daysBetween <= 16);
        OpenMeteoResponse apiWeather = null;

        if (isPast) {
            // Tier 1: Target is in the past -> Get actual historical weather
            System.out.println("Target is in the past. Fetching averaged South India archive weather...");

            apiWeather = new OpenMeteoResponse();
            apiWeather.hourly =
                    aggregateWeather(
                            "archive",
                            targetDate,
                            targetDate
                    );

        } else if (useForecastApi) {
            // Tier 2: Target is within 16 days -> Get physics-based forecast
            System.out.println("Target within 16 days. Fetching averaged South India forecast weather...");

            apiWeather = new OpenMeteoResponse();
            apiWeather.hourly =
                    aggregateWeather(
                            "forecast",
                            targetDate,
                            targetDate
                    );

        } else {
            // Tier 3: Target is far future -> Fall back to XGBoost Weather Models
            System.out.println("Target date > 16 days. Using ML Models for weather prediction...");
        }

        // --- 3. RECURSIVE FORECASTING LOOP ---
        for (int h = 0; h < 24; h++) {
            LocalDateTime currentHour = targetDate.atTime(h, 0);
            float[] timeFeatures = generateTimeFeatures(currentHour);

            int tSize = rollingTemp.size();
            int hSize = rollingHum.size();
            int dSize = rollingDemand.size();

            float tempLag1 = rollingTemp.get(tSize - 1);
            float tempLag24 = rollingTemp.get(tSize - 24);
            float humLag1 = rollingHum.get(hSize - 1);
            float humLag24 = rollingHum.get(hSize - 24);

            float predTemp;
            float predHum;

            // Apply Weather Strategy (Use API if it was fetched successfully)
            if ((isPast || useForecastApi) && apiWeather != null && apiWeather.hourly != null) {
                predTemp = apiWeather.hourly.temperature_2m.get(h);
                predHum = apiWeather.hourly.relative_humidity_2m.get(h);
            } else {
                // Generate Weather via ML
                float[] weatherInput = new float[]{
                        timeFeatures[0], timeFeatures[1], timeFeatures[2], timeFeatures[3],
                        timeFeatures[4], timeFeatures[5], timeFeatures[6], timeFeatures[7],
                        tempLag1, tempLag24, humLag1, humLag24
                };
                predTemp = predictSingleRow(tempModel, weatherInput);
                predHum = predictSingleRow(humidityModel, weatherInput);
            }

            // Extract Demand Lags
            float dLag1 = rollingDemand.get(dSize - 1);
            float dLag2 = rollingDemand.get(dSize - 2);
            float dLag3 = rollingDemand.get(dSize - 3);
            float dLag6 = rollingDemand.get(dSize - 6);
            float dLag12 = rollingDemand.get(dSize - 12);
            float dLag24 = rollingDemand.get(dSize - 24);
            float dLag48 = rollingDemand.get(dSize - 48);

            // Predict Demand
            float[] demandInput = new float[]{
                    timeFeatures[0], timeFeatures[1], timeFeatures[2], timeFeatures[3],
                    timeFeatures[4], timeFeatures[5], timeFeatures[6], timeFeatures[7],
                    timeFeatures[8], timeFeatures[9], timeFeatures[10], timeFeatures[11],
                    timeFeatures[12], timeFeatures[13],
                    predTemp, predHum, tempLag1, tempLag24, humLag1, humLag24,
                    dLag1, dLag2, dLag3, dLag6, dLag12, dLag24, dLag48
            };

            float predDemand = predictSingleRow(demandModel, demandInput);

            dailyForecast.add(new HourlyForecast(h, predTemp, predHum, predDemand));

            // Append Predictions to Rolling Windows to power the next hour
            rollingTemp.add(predTemp);
            rollingHum.add(predHum);
            rollingDemand.add(predDemand);
        }

        return dailyForecast;
    }

    private float predictSingleRow(Booster model, float[] features) throws XGBoostError {
        // Keeps Float.NaN so XGBoost understands 0 is a real number
        DMatrix matrix = new DMatrix(features, 1, features.length, Float.NaN);
        float[][] prediction = model.predict(matrix);
        matrix.dispose();
        return prediction[0][0];
    }

    private float[] generateTimeFeatures(LocalDateTime dt) {
        float hour = dt.getHour();
        float month = dt.getMonthValue();
        float dow = dt.getDayOfWeek().getValue() - 1;
        float doy = dt.getDayOfYear();

        float isWeekend = (dow >= 5) ? 1.0f : 0.0f;
        float quarter = (float) ((month - 1) / 3 + 1);

        float hourSin = roundTo6Decimals((float) Math.sin(2 * Math.PI * hour / 24.0));
        float hourCos = roundTo6Decimals((float) Math.cos(2 * Math.PI * hour / 24.0));
        float monthSin = roundTo6Decimals((float) Math.sin(2 * Math.PI * month / 12.0));
        float monthCos = roundTo6Decimals((float) Math.cos(2 * Math.PI * month / 12.0));
        float dowSin = roundTo6Decimals((float) Math.sin(2 * Math.PI * dow / 7.0));
        float dowCos = roundTo6Decimals((float) Math.cos(2 * Math.PI * dow / 7.0));
        float doySin = roundTo6Decimals((float) Math.sin(2 * Math.PI * doy / 365.0));
        float doyCos = roundTo6Decimals((float) Math.cos(2 * Math.PI * doy / 365.0));

        return new float[]{
                hourSin, hourCos, monthSin, monthCos, dowSin, dowCos, doySin, doyCos,
                hour, month, dow, doy, isWeekend, quarter
        };
    }

    private float roundTo6Decimals(float value) {
        return Math.round(value * 1000000.0f) / 1000000.0f;
    }
}

//}package com.project.energy_forecasting.Service;
/// /
/// /import com.project.energy_forecasting.Dto.DynamicSeed;
/// /import com.project.energy_forecasting.Dto.HourlyForecast;
/// /import com.project.energy_forecasting.Dto.OpenMeteoResponse;
/// /import jakarta.annotation.PostConstruct;
/// /import ml.dmlc.xgboost4j.java.Booster;
/// /import ml.dmlc.xgboost4j.java.DMatrix;
/// /import ml.dmlc.xgboost4j.java.XGBoost;
/// /import ml.dmlc.xgboost4j.java.XGBoostError;
/// /import org.springframework.beans.factory.annotation.Autowired;
/// /import org.springframework.core.io.ClassPathResource;
/// /import org.springframework.stereotype.Service;
/// /import org.springframework.web.client.RestTemplate;
/// /
/// ///import javax.annotation.PostConstruct;
/// /import java.io.BufferedReader;
/// /import java.io.InputStreamReader;
/// /import java.time.LocalDate;
/// /import java.time.LocalDateTime;
/// /import java.time.format.DateTimeFormatter;
/// /import java.time.temporal.ChronoUnit;
/// /import java.util.ArrayList;
/// /import java.util.HashMap;
/// /import java.util.List;
/// /import java.util.Map;
/// /
/// /@Service
/// /public class DemandForecastingService {
/// /
/// /    private Booster tempModel;
/// /    private Booster humidityModel;
/// /    private Booster demandModel;
/// /
/// /    @Autowired
/// /    private RestTemplate restTemplate;
/// /
/// /    // Stores the historical dataset in memory for the demand lags
/// /    private Map<String, Float> historicalDemandDb = new HashMap<>();
/// /
/// /    @PostConstruct
/// /    public void init() throws Exception {
/// /        this.tempModel = XGBoost.loadModel("src/main/resources/models/weather_temperature_2m.json");
/// /        this.humidityModel = XGBoost.loadModel("src/main/resources/models/weather_humidity.json");
/// /        this.demandModel = XGBoost.loadModel("src/main/resources/models/xgb_demand_model.json");
/// /
/// /        loadFullHistoricalData("models/electricity_demand_2020_2025.csv");
/// /    }
/// /
/// /    private void loadFullHistoricalData(String resourcePath) throws Exception {
/// /        ClassPathResource resource = new ClassPathResource(resourcePath);
/// /        try (BufferedReader br = new BufferedReader(new InputStreamReader(resource.getInputStream()))) {
/// /            String line;
/// /            boolean isHeader = true;
/// /            while ((line = br.readLine()) != null) {
/// /                if (isHeader) { isHeader = false; continue; }
/// /                String[] values = line.split(",");
/// /                historicalDemandDb.put(values[0], Float.parseFloat(values[6])); // Column 6 is demand_mw
/// /            }
/// /        }
/// /        System.out.println("Historical DB loaded with " + historicalDemandDb.size() + " records.");
/// /    }
/// /
/// /    /**
/// /     * Dynamically builds the 48-hour seed for lag features.
/// /     * Uses the Archive API. If the target is in the future, steps back to a valid past year (e.g., 2025).
/// /     */
/// /    private DynamicSeed buildDynamicSeed(LocalDate targetDate) {
/// /        List<Float> seedTemp = new ArrayList<>();
/// /        List<Float> seedHum = new ArrayList<>();
/// /        List<Float> seedDemand = new ArrayList<>();
/// /
/// /        // Start with the 48 hours immediately preceding the target date
/// /        LocalDate proxyStartDate = targetDate.minusDays(2);
/// /        LocalDate proxyEndDate = targetDate.minusDays(1);
/// /
/// /        // Define the "Safe Past" limit.
/// /        // 1. Archive API limits to ~5 days ago.
/// /        // 2. Your CSV ends at 2025-12-31.
/// /        // We pick the most restrictive date to ensure both API and CSV have the data.
/// /        LocalDate safeArchiveLimit = LocalDate.now().minusDays(5);
/// /        LocalDate maxCsvDate = LocalDate.of(2025, 12, 31);
/// /        LocalDate safeLimit = safeArchiveLimit.isBefore(maxCsvDate) ? safeArchiveLimit : maxCsvDate;
/// /
/// /        // CRITICAL LOGIC: If the user wants 2028, this loops back by 364 days (52 weeks)
/// /        // until the proxy dates safely land in 2025 (or whatever the safe valid past is).
/// /        while (proxyEndDate.isAfter(safeLimit)) {
/// /            proxyStartDate = proxyStartDate.minusDays(364);
/// /            proxyEndDate = proxyEndDate.minusDays(364);
/// /        }
/// /
/// /        // Fetch 48-hour Lag Features via ARCHIVE API

        OpenMeteoResponse.Hourly pastWeather =
                aggregateWeather(
                        "archive",
                        proxyStartDate,
                        proxyEndDate
                );
/// /
/// /        // Fetch 48-hour Demand Lag Features from Local CSV
/// /        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
/// /
/// /        for (int day = 0; day < 2; day++) {
/// /            LocalDate currentProxyDay = proxyStartDate.plusDays(day);
/// /            for (int h = 0; h < 24; h++) {
/// /                seedTemp.add(pastWeather.temperature_2m.get((day * 24) + h));
/// /                seedHum.add(pastWeather.relative_humidity_2m.get((day * 24) + h));
/// /
/// /                String lookupKey = currentProxyDay.atTime(h, 0).format(formatter);
/// /                seedDemand.add(historicalDemandDb.getOrDefault(lookupKey, 2500.0f));
/// /            }
/// /        }
/// /
/// /        return new DynamicSeed(seedTemp, seedHum, seedDemand);
/// /    }
/// /
/// /
    private OpenMeteoResponse.Hourly aggregateWeather(
            String apiType,
            LocalDate startDate,
            LocalDate endDate
    ) {

        List<Float> avgTemp = new ArrayList<>();
        List<Float> avgHumidity = new ArrayList<>();

        boolean initialized = false;

        for (double[] city : SOUTH_CITIES) {

            double lat = city[0];
            double lon = city[1];

            String url;

            if (apiType.equals("forecast")) {

                url = String.format(
                        "https://api.open-meteo.com/v1/forecast" +
                                "?latitude=%f" +
                                "&longitude=%f" +
                                "&hourly=temperature_2m,relative_humidity_2m" +
                                "&start_date=%s" +
                                "&end_date=%s",
                        lat,
                        lon,
                        startDate.toString(),
                        endDate.toString()
                );

            } else {

                url = String.format(
                        "https://archive-api.open-meteo.com/v1/archive" +
                                "?latitude=%f" +
                                "&longitude=%f" +
                                "&hourly=temperature_2m,relative_humidity_2m" +
                                "&start_date=%s" +
                                "&end_date=%s",
                        lat,
                        lon,
                        startDate.toString(),
                        endDate.toString()
                );
            }

            OpenMeteoResponse response =
                    restTemplate.getForObject(
                            url,
                            OpenMeteoResponse.class
                    );

            List<Float> cityTemp =
                    response.hourly.temperature_2m;

            List<Float> cityHumidity =
                    response.hourly.relative_humidity_2m;

            if (!initialized) {

                for (int i = 0; i < cityTemp.size(); i++) {
                    avgTemp.add(0f);
                    avgHumidity.add(0f);
                }

                initialized = true;
            }

            for (int i = 0; i < cityTemp.size(); i++) {

                avgTemp.set(
                        i,
                        avgTemp.get(i) + cityTemp.get(i)
                );

                avgHumidity.set(
                        i,
                        avgHumidity.get(i) + cityHumidity.get(i)
                );
            }
        }

        for (int i = 0; i < avgTemp.size(); i++) {

            avgTemp.set(
                    i,
                    avgTemp.get(i) / SOUTH_CITIES.length
            );

            avgHumidity.set(
                    i,
                    avgHumidity.get(i) / SOUTH_CITIES.length
            );
        }

        OpenMeteoResponse.Hourly hourly =
                new OpenMeteoResponse.Hourly();

        hourly.temperature_2m = avgTemp;
        hourly.relative_humidity_2m = avgHumidity;

        return hourly;
    }

    public List<HourlyForecast> predictForDate(LocalDate targetDate) throws XGBoostError {
/// /
/// /        // --- 1. GET LAG FEATURES (Always from the past) ---
/// /        DynamicSeed dynamicSeed = buildDynamicSeed(targetDate);
/// /
/// /        List<Float> rollingTemp = new ArrayList<>(dynamicSeed.temp);
/// /        List<Float> rollingHum = new ArrayList<>(dynamicSeed.hum);
/// /        List<Float> rollingDemand = new ArrayList<>(dynamicSeed.demand);
/// /
/// /        List<HourlyForecast> dailyForecast = new ArrayList<>();
/// /
/// /        // --- 2. DETERMINE TARGET WEATHER STRATEGY (<16 days vs ML) ---
/// /        LocalDate today = LocalDate.now();
/// /        long daysBetween = ChronoUnit.DAYS.between(today, targetDate);
/// /
/// /        // Use Forecast API if target date is today or within the next 16 days
/// /        boolean useForecastApi = (daysBetween >= 0 && daysBetween <= 16);
/// /        OpenMeteoResponse apiWeather = null;
/// /
/// /        if (useForecastApi) {
/// /            String forecastUrl = String.format(
/// /                "https://api.open-meteo.com/v1/forecast?latitude=17.3850&longitude=78.4867&hourly=temperature_2m,relative_humidity_2m&start_date=%s&end_date=%s",
/// /                targetDate.toString(), targetDate.toString()
/// /            );
/// /            System.out.println("Target within 16 days. Fetching weather from Forecast API: " + forecastUrl);
/// /            apiWeather = restTemplate.getForObject(forecastUrl, OpenMeteoResponse.class);
/// /        } else {
/// /            System.out.println("Target date > 16 days. Using ML Models for weather prediction...");
/// /        }
/// /
/// /        // --- 3. RECURSIVE FORECASTING LOOP ---
/// /        for (int h = 0; h < 24; h++) {
/// /            LocalDateTime currentHour = targetDate.atTime(h, 0);
/// /            float[] timeFeatures = generateTimeFeatures(currentHour);
/// /
/// /            int tSize = rollingTemp.size();
/// /            int hSize = rollingHum.size();
/// /            int dSize = rollingDemand.size();
/// /
/// /            float tempLag1 = rollingTemp.get(tSize - 1);
/// /            float tempLag24 = rollingTemp.get(tSize - 24);
/// /            float humLag1 = rollingHum.get(hSize - 1);
/// /            float humLag24 = rollingHum.get(hSize - 24);
/// /
/// /            float predTemp;
/// /            float predHum;
/// /
/// /            // Apply Weather Strategy
/// /            if (useForecastApi && apiWeather != null && apiWeather.hourly != null) {
/// /                predTemp = apiWeather.hourly.temperature_2m.get(h);
/// /                predHum = apiWeather.hourly.relative_humidity_2m.get(h);
/// /            } else {
/// /                float[] weatherInput = new float[]{
/// /                        timeFeatures[0], timeFeatures[1], timeFeatures[2], timeFeatures[3],
/// /                        timeFeatures[4], timeFeatures[5], timeFeatures[6], timeFeatures[7],
/// /                        tempLag1, tempLag24, humLag1, humLag24
/// /                };
/// /                predTemp = predictSingleRow(tempModel, weatherInput);
/// /                predHum = predictSingleRow(humidityModel, weatherInput);
/// /            }
/// /
/// /            // Extract Demand Lags
/// /            float dLag1 = rollingDemand.get(dSize - 1);
/// /            float dLag2 = rollingDemand.get(dSize - 2);
/// /            float dLag3 = rollingDemand.get(dSize - 3);
/// /            float dLag6 = rollingDemand.get(dSize - 6);
/// /            float dLag12 = rollingDemand.get(dSize - 12);
/// /            float dLag24 = rollingDemand.get(dSize - 24);
/// /            float dLag48 = rollingDemand.get(dSize - 48);
/// /
/// /            // Predict Demand
/// /            float[] demandInput = new float[]{
/// /                    timeFeatures[0], timeFeatures[1], timeFeatures[2], timeFeatures[3],
/// /                    timeFeatures[4], timeFeatures[5], timeFeatures[6], timeFeatures[7],
/// /                    timeFeatures[8], timeFeatures[9], timeFeatures[10], timeFeatures[11],
/// /                    timeFeatures[12], timeFeatures[13],
/// /                    predTemp, predHum, tempLag1, tempLag24, humLag1, humLag24,
/// /                    dLag1, dLag2, dLag3, dLag6, dLag12, dLag24, dLag48
/// /            };
/// /
/// /            float predDemand = predictSingleRow(demandModel, demandInput);
/// /
/// /            dailyForecast.add(new HourlyForecast(h, predTemp, predHum, predDemand));
/// /
/// /            // Append Predictions to Rolling Windows to power the next hour
/// /            rollingTemp.add(predTemp);
/// /            rollingHum.add(predHum);
/// /            rollingDemand.add(predDemand);
/// /        }
/// /
/// /        return dailyForecast;
/// /    }
/// /
/// /    private float predictSingleRow(Booster model, float[] features) throws XGBoostError {
/// /        // FIXED: Added Float.NaN as the 4th parameter.
/// /        // This forces XGBoost to treat 0.0f as an actual number!
/// /        DMatrix matrix = new DMatrix(features, 1, features.length, Float.NaN);
/// /
/// /        float[][] prediction = model.predict(matrix);
/// /        matrix.dispose();
/// /
/// /        return prediction[0][0];
/// /    }
/// /
/// /    private float[] generateTimeFeatures(LocalDateTime dt) {
/// /        float hour = dt.getHour();
/// /        float month = dt.getMonthValue();
/// /        float dow = dt.getDayOfWeek().getValue() - 1;
/// /        float doy = dt.getDayOfYear();
/// /
/// /        float isWeekend = (dow >= 5) ? 1.0f : 0.0f;
/// /        float quarter = (float) ((month - 1) / 3 + 1);
/// /
/// /        float hourSin = roundTo6Decimals((float) Math.sin(2 * Math.PI * hour / 24.0));
/// /        float hourCos = roundTo6Decimals((float) Math.cos(2 * Math.PI * hour / 24.0));
/// /        float monthSin = roundTo6Decimals((float) Math.sin(2 * Math.PI * month / 12.0));
/// /        float monthCos = roundTo6Decimals((float) Math.cos(2 * Math.PI * month / 12.0));
/// /        float dowSin = roundTo6Decimals((float) Math.sin(2 * Math.PI * dow / 7.0));
/// /        float dowCos = roundTo6Decimals((float) Math.cos(2 * Math.PI * dow / 7.0));
/// /        float doySin = roundTo6Decimals((float) Math.sin(2 * Math.PI * doy / 365.0));
/// /        float doyCos = roundTo6Decimals((float) Math.cos(2 * Math.PI * doy / 365.0));
/// /
/// /        return new float[]{
/// /                hourSin, hourCos, monthSin, monthCos, dowSin, dowCos, doySin, doyCos,
/// /                hour, month, dow, doy, isWeekend, quarter
/// /        };
/// /    }
/// /
/// /    // Helper method to truncate floats to 6 decimal places
/// /    private float roundTo6Decimals(float value) {
/// /        return Math.round(value * 1000000.0f) / 1000000.0f;
/// /    }
/// /
/// /}



//import com.project.energy_forecasting.Dto.HourlyForecast;
//import jakarta.annotation.PostConstruct;
//import ml.dmlc.xgboost4j.java.Booster;
//import ml.dmlc.xgboost4j.java.DMatrix;
//import ml.dmlc.xgboost4j.java.XGBoost;
//import ml.dmlc.xgboost4j.java.XGBoostError;
//import org.springframework.core.io.ClassPathResource;
//import org.springframework.stereotype.Service;
//
////import javax.annotation.PostConstruct;
//import java.io.BufferedReader;
//import java.io.InputStreamReader;
//import java.time.LocalDate;
//import java.time.LocalDateTime;
//import java.util.ArrayList;
//import java.util.List;
//
//@Service
//public class DemandForecastingService {
//
//    private Booster tempModel;
//    private Booster humidityModel;
//    private Booster demandModel;
//
//    // Static seed arrays loaded from CSV
//    private List<Float> baseSeedTemp = new ArrayList<>();
//    private List<Float> baseSeedHum = new ArrayList<>();
//    private List<Float> baseSeedDemand = new ArrayList<>();
//
//    @PostConstruct
//    public void init() throws Exception {
//        this.tempModel = XGBoost.loadModel("src/main/resources/models/weather_temperature_2m.json");
//        this.humidityModel = XGBoost.loadModel("src/main/resources/models/weather_humidity.json");
//        this.demandModel = XGBoost.loadModel("src/main/resources/models/xgb_demand_model.json");
//
//        // LOAD THE EXACT SAME SEED PYTHON IS USING
//        loadStaticSeedFromCsv("models/demand_seed.csv");
//    }
//
//    private void loadStaticSeedFromCsv(String resourcePath) throws Exception {
//        org.springframework.core.io.ClassPathResource resource = new org.springframework.core.io.ClassPathResource(resourcePath);
//
//        List<Float> allTemp = new ArrayList<>();
//        List<Float> allHum = new ArrayList<>();
//        List<Float> allDemand = new ArrayList<>();
//
//        try (BufferedReader br = new BufferedReader(new InputStreamReader(resource.getInputStream()))) {
//            String line = br.readLine();
//            if (line == null) return;
//
//            // 1. EXACT COLUMN MATCHING
//            String[] headers = line.split(",");
//            int tempIdx = -1, humIdx = -1, demandIdx = -1;
//
//            for (int i = 0; i < headers.length; i++) {
//                String h = headers[i].trim().toLowerCase();
//                // We MUST use .equals() so it doesn't accidentally grab lag columns!
//                if (h.equals("temperature_2m")) tempIdx = i;
//                if (h.equals("humidity")) humIdx = i;
//                if (h.equals("demand_mw")) demandIdx = i;
//            }
//
//            // Safety check so it crashes with a helpful error if it can't find them
//            if (tempIdx == -1 || humIdx == -1 || demandIdx == -1) {
//                throw new RuntimeException("CRITICAL: Could not find exact columns 'temperature_2m', 'humidity', or 'demand_mw' in demand_seed.csv. Found headers: " + line);
//            }
//
//            // 2. READ DATA
//            while ((line = br.readLine()) != null) {
//                String[] values = line.split(",");
//                allTemp.add(Float.parseFloat(values[tempIdx]));
//                allHum.add(Float.parseFloat(values[humIdx]));
//                allDemand.add(Float.parseFloat(values[demandIdx]));
//            }
//        }
//
//        // Keep only the last 48 hours
//        int startIndex = Math.max(0, allDemand.size() - 48);
//        this.baseSeedDemand = allDemand.subList(startIndex, allDemand.size());
//        this.baseSeedTemp = allTemp.subList(startIndex, allTemp.size());
//        this.baseSeedHum = allHum.subList(startIndex, allHum.size());
//
//        System.out.println("Static Seed loaded with EXACT column matching. Last 48 rows extracted.");
//    }
//
//
    private OpenMeteoResponse.Hourly aggregateWeather(
            String apiType,
            LocalDate startDate,
            LocalDate endDate
    ) {

        List<Float> avgTemp = new ArrayList<>();
        List<Float> avgHumidity = new ArrayList<>();

        boolean initialized = false;

        for (double[] city : SOUTH_CITIES) {

            double lat = city[0];
            double lon = city[1];

            String url;

            if (apiType.equals("forecast")) {

                url = String.format(
                        "https://api.open-meteo.com/v1/forecast" +
                                "?latitude=%f" +
                                "&longitude=%f" +
                                "&hourly=temperature_2m,relative_humidity_2m" +
                                "&start_date=%s" +
                                "&end_date=%s",
                        lat,
                        lon,
                        startDate.toString(),
                        endDate.toString()
                );

            } else {

                url = String.format(
                        "https://archive-api.open-meteo.com/v1/archive" +
                                "?latitude=%f" +
                                "&longitude=%f" +
                                "&hourly=temperature_2m,relative_humidity_2m" +
                                "&start_date=%s" +
                                "&end_date=%s",
                        lat,
                        lon,
                        startDate.toString(),
                        endDate.toString()
                );
            }

            OpenMeteoResponse response =
                    restTemplate.getForObject(
                            url,
                            OpenMeteoResponse.class
                    );

            List<Float> cityTemp =
                    response.hourly.temperature_2m;

            List<Float> cityHumidity =
                    response.hourly.relative_humidity_2m;

            if (!initialized) {

                for (int i = 0; i < cityTemp.size(); i++) {
                    avgTemp.add(0f);
                    avgHumidity.add(0f);
                }

                initialized = true;
            }

            for (int i = 0; i < cityTemp.size(); i++) {

                avgTemp.set(
                        i,
                        avgTemp.get(i) + cityTemp.get(i)
                );

                avgHumidity.set(
                        i,
                        avgHumidity.get(i) + cityHumidity.get(i)
                );
            }
        }

        for (int i = 0; i < avgTemp.size(); i++) {

            avgTemp.set(
                    i,
                    avgTemp.get(i) / SOUTH_CITIES.length
            );

            avgHumidity.set(
                    i,
                    avgHumidity.get(i) / SOUTH_CITIES.length
            );
        }

        OpenMeteoResponse.Hourly hourly =
                new OpenMeteoResponse.Hourly();

        hourly.temperature_2m = avgTemp;
        hourly.relative_humidity_2m = avgHumidity;

        return hourly;
    }

    public List<HourlyForecast> predictForDate(LocalDate targetDate) throws XGBoostError {
//
//        // Initialize windows with the static CSV seed (Just like Python does!)
//        List<Float> rollingTemp = new ArrayList<>(this.baseSeedTemp);
//        List<Float> rollingHum = new ArrayList<>(this.baseSeedHum);
//        List<Float> rollingDemand = new ArrayList<>(this.baseSeedDemand);
//
//        List<HourlyForecast> dailyForecast = new ArrayList<>();
//
//        for (int h = 0; h < 24; h++) {
//            LocalDateTime currentHour = targetDate.atTime(h, 0);
//            float[] timeFeatures = generateTimeFeatures(currentHour);
//
//            int tSize = rollingTemp.size();
//            int hSize = rollingHum.size();
//            int dSize = rollingDemand.size();
//
//            float tempLag1 = rollingTemp.get(tSize - 1);
//            float tempLag24 = rollingTemp.get(tSize - 24);
//            float humLag1 = rollingHum.get(hSize - 1);
//            float humLag24 = rollingHum.get(hSize - 24);
//
//            // Predict Weather
//            float[] weatherInput = new float[]{
//                    timeFeatures[0], timeFeatures[1], timeFeatures[2], timeFeatures[3],
//                    timeFeatures[4], timeFeatures[5], timeFeatures[6], timeFeatures[7],
//                    tempLag1, tempLag24, humLag1, humLag24
//            };
//            if (h == 0) {
//                System.out.println("Java X_Weather Hour 0: " + java.util.Arrays.toString(weatherInput));
//            }
//            float predTemp = predictSingleRow(tempModel, weatherInput);
//            float predHum = predictSingleRow(humidityModel, weatherInput);
//
//            // Extract Demand Lags
//            float dLag1 = rollingDemand.get(dSize - 1);
//            float dLag2 = rollingDemand.get(dSize - 2);
//            float dLag3 = rollingDemand.get(dSize - 3);
//            float dLag6 = rollingDemand.get(dSize - 6);
//            float dLag12 = rollingDemand.get(dSize - 12);
//            float dLag24 = rollingDemand.get(dSize - 24);
//            float dLag48 = rollingDemand.get(dSize - 48);
//
//            // Predict Demand
//            float[] demandInput = new float[]{
//                    timeFeatures[0], timeFeatures[1], timeFeatures[2], timeFeatures[3],
//                    timeFeatures[4], timeFeatures[5], timeFeatures[6], timeFeatures[7],
//                    timeFeatures[8], timeFeatures[9], timeFeatures[10], timeFeatures[11],
//                    timeFeatures[12], timeFeatures[13],
//                    predTemp, predHum, tempLag1, tempLag24, humLag1, humLag24,
//                    dLag1, dLag2, dLag3, dLag6, dLag12, dLag24, dLag48
//            };
//
//            float predDemand = predictSingleRow(demandModel, demandInput);
//
//            dailyForecast.add(new HourlyForecast(h, predTemp, predHum, predDemand));
//
//            // Append Predictions
//            rollingTemp.add(predTemp);
//            rollingHum.add(predHum);
//            rollingDemand.add(predDemand);
//        }
//
//        return dailyForecast;
//    }
//
//    private float predictSingleRow(Booster model, float[] features) throws XGBoostError {
//        // Keep the NaN indicator! It's still best practice.
//        DMatrix matrix = new DMatrix(features, 1, features.length, Float.NaN);
//        float[][] prediction = model.predict(matrix);
//        matrix.dispose();
//        return prediction[0][0];
//    }
//
//    private float[] generateTimeFeatures(LocalDateTime dt) {
//        float hour = dt.getHour();
//        float month = dt.getMonthValue();
//        float dow = dt.getDayOfWeek().getValue() - 1;
//        float doy = dt.getDayOfYear();
//
//        float isWeekend = (dow >= 5) ? 1.0f : 0.0f;
//        float quarter = (float) ((month - 1) / 3 + 1);
//
//        float hourSin = (float) Math.sin(2 * Math.PI * hour / 24.0);
//        float hourCos = (float) Math.cos(2 * Math.PI * hour / 24.0);
//        float monthSin = (float) Math.sin(2 * Math.PI * month / 12.0);
//        float monthCos = (float) Math.cos(2 * Math.PI * month / 12.0);
//        float dowSin = (float) Math.sin(2 * Math.PI * dow / 7.0);
//        float dowCos = (float) Math.cos(2 * Math.PI * dow / 7.0);
//        float doySin = (float) Math.sin(2 * Math.PI * doy / 365.0);
//        float doyCos = (float) Math.cos(2 * Math.PI * doy / 365.0);
//
//        return new float[]{
//                hourSin, hourCos, monthSin, monthCos, dowSin, dowCos, doySin, doyCos,
//                hour, month, dow, doy, isWeekend, quarter
//        };
//    }
//
//
//}