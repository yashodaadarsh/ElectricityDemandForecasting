import React, { useState, useEffect } from 'react';
import {
  LineChart, Line, XAxis, YAxis, CartesianGrid, Tooltip, Legend, ResponsiveContainer, AreaChart, Area
} from 'recharts';

function App() {
  const getTodayStr = () => {
    const d = new Date();
    const year = d.getFullYear();
    const month = String(d.getMonth() + 1).padStart(2, '0');
    const day = String(d.getDate()).padStart(2, '0');
    return `${year}-${month}-${day}`;
  };

  const getFutureDateStr = (daysAhead) => {
    const d = new Date();
    d.setDate(d.getDate() + daysAhead);
    const year = d.getFullYear();
    const month = String(d.getMonth() + 1).padStart(2, '0');
    const day = String(d.getDate()).padStart(2, '0');
    return `${year}-${month}-${day}`;
  };

  const quickDatesList = [
    { label: 'Today', days: 0 },
    { label: 'Tomorrow', days: 1 },
    { label: 'In 3 Days', days: 3 },
    { label: 'In 7 Days', days: 7 },
    { label: 'In 14 Days', days: 14 }
  ];

  const [targetDate, setTargetDate] = useState(getTodayStr());
  const [forecastData, setForecastData] = useState([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState(null);
  const [activeTab, setActiveTab] = useState('chart');
  const [serverStatus, setServerStatus] = useState('checking'); // 'checking', 'online', 'offline'

  const [summary, setSummary] = useState({
    peak: 0,
    peakHour: 0,
    min: 0,
    minHour: 0,
    avg: 0,
    totalMWh: 0,
    maxTemp: 0,
    minTemp: 0,
    avgHumidity: 0
  });

  // Check backend server status on mount
  useEffect(() => {
    checkBackendStatus();
  }, []);

  const getApiUrl = (dateStr) => {
    let baseUrl = window._env_?.VITE_API_URL;
    if (!baseUrl || baseUrl === '__BACKEND_URL__') {
      // Fallback for development/unconfigured environments
      baseUrl = 'http://localhost:8080';
    }
    // Clean trailing slash if present
    if (baseUrl.endsWith('/')) {
      baseUrl = baseUrl.slice(0, -1);
    }
    return `${baseUrl}/api/v1/forecast/demand?date=${dateStr}`;
  };

  const checkBackendStatus = async () => {
    setServerStatus('checking');
    try {
      // Fast check pinging the demand API with today's date
      const testDate = getTodayStr();
      const response = await fetch(getApiUrl(testDate));
      if (response.ok) {
        setServerStatus('online');
      } else {
        setServerStatus('offline');
      }
    } catch (err) {
      setServerStatus('offline');
    }
  };

  const fetchForecast = async (dateToFetch) => {
    const dateStr = dateToFetch || targetDate;
    if (!dateStr) return;

    setLoading(true);
    setError(null);
    setForecastData([]);

    try {
      const response = await fetch(getApiUrl(dateStr));
      if (!response.ok) {
        throw new Error('Failed to retrieve forecasting data from backend. Make sure the Spring Boot server is running.');
      }

      const data = await response.json();
      setForecastData(data);
      setServerStatus('online'); // Set online since request succeeded

      if (data.length > 0) {
        const demands = data.map(d => d.predictedDemand);
        const temps = data.map(d => d.predictedTemp);
        const humidities = data.map(d => d.predictedHumidity);

        const peakVal = Math.max(...demands);
        const peakIndex = demands.indexOf(peakVal);

        const minVal = Math.min(...demands);
        const minIndex = demands.indexOf(minVal);

        const avgVal = demands.reduce((a, b) => a + b, 0) / demands.length;
        const totalEnergyMWh = demands.reduce((a, b) => a + b, 0); // 1-hour intervals, so MW * 1h = MWh

        setSummary({
          peak: peakVal.toFixed(1),
          peakHour: data[peakIndex].hour,
          min: minVal.toFixed(1),
          minHour: data[minIndex].hour,
          avg: avgVal.toFixed(1),
          totalMWh: totalEnergyMWh.toFixed(1),
          maxTemp: Math.max(...temps).toFixed(1),
          minTemp: Math.min(...temps).toFixed(1),
          avgHumidity: (humidities.reduce((a, b) => a + b, 0) / humidities.length).toFixed(1)
        });
      }
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  };

  const handleFormSubmit = (e) => {
    e.preventDefault();
    fetchForecast(targetDate);
  };

  const selectQuickDate = (days) => {
    const selected = getFutureDateStr(days);
    setTargetDate(selected);
    fetchForecast(selected);
  };

  const downloadCSV = () => {
    if (!forecastData || forecastData.length === 0) return;
    const headers = ['Hour', 'Temperature (°C)', 'Humidity (%)', 'Demand (MW)'];
    const rows = forecastData.map(row => [
      `${row.hour}:00`,
      row.predictedTemp.toFixed(2),
      row.predictedHumidity.toFixed(2),
      row.predictedDemand.toFixed(2)
    ]);

    const csvContent = "data:text/csv;charset=utf-8,"
      + [headers.join(','), ...rows.map(e => e.join(','))].join('\n');

    const encodedUri = encodeURI(csvContent);
    const link = document.createElement("a");
    link.setAttribute("href", encodedUri);
    link.setAttribute("download", `ElectricFlow_Forecast_${targetDate}.csv`);
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
  };

  // Recharts Custom Tooltip Component
  const CustomTooltip = ({ active, payload, label }) => {
    if (active && payload && payload.length) {
      return (
        <div className="custom-tooltip">
          <p className="tooltip-time">{`${label}:00 Hours`}</p>
          {payload.map((item, idx) => (
            <div key={idx} className="tooltip-row">
              <span className="label" style={{ color: item.color }}>{item.name}:</span>
              <span className="val" style={{ color: item.color }}>
                {parseFloat(item.value).toFixed(1)}
                {item.name.includes('Demand') ? ' MW' : item.name.includes('Temp') ? ' °C' : ' %'}
              </span>
            </div>
          ))}
        </div>
      );
    }
    return null;
  };

  return (
    <div className="dashboard-container">
      {/* ─── APP HEADER ─── */}
      <header className="app-header">
        <div className="brand-section">
          <div className="logo-icon">⚡</div>
          <div>
            <h1 className="app-title">ElectricFlow</h1>
            <p style={{ fontSize: '12px', color: 'var(--text-muted)' }}>AI-Powered Electricity Demand Forecaster</p>
          </div>
        </div>

        <div className="status-badge">
          <div className={`status-dot ${serverStatus}`}></div>
          <span style={{ textTransform: 'capitalize' }}>Backend: {serverStatus}</span>
          {serverStatus === 'offline' && (
            <button
              onClick={checkBackendStatus}
              className="btn-secondary"
              style={{ padding: '2px 8px', fontSize: '10px', marginLeft: '6px' }}
            >
              Retry
            </button>
          )}
        </div>
      </header>

      {/* ─── CONTROL PANEL / INPUT FORM ─── */}
      <div className="controls-card">
        <form onSubmit={handleFormSubmit} className="search-form">
          <div className="form-group" style={{ flex: '2 1 200px' }}>
            <label className="form-label" htmlFor="target-date">Forecast Target Date</label>
            <input
              id="target-date"
              type="date"
              className="date-input"
              value={targetDate}
              onChange={(e) => setTargetDate(e.target.value)}
              required
            />
          </div>
          <button
            type="submit"
            disabled={loading}
            className="btn-primary"
          >
            {loading ? (
              <>
                <div className="spinner"></div>
                <span>Predicting...</span>
              </>
            ) : 'Generate Forecast'}
          </button>
        </form>

        <div className="quick-dates">
          <span style={{ fontSize: '12px', color: 'var(--text-muted)', display: 'flex', alignItems: 'center', marginRight: '6px' }}>Quick Select:</span>
          {quickDatesList.map((qDate) => {
            const isSelected = getFutureDateStr(qDate.days) === targetDate;
            return (
              <button
                key={qDate.label}
                type="button"
                className={`btn-secondary ${isSelected ? 'active' : ''}`}
                onClick={() => selectQuickDate(qDate.days)}
              >
                {qDate.label}
              </button>
            );
          })}
        </div>
      </div>

      {/* ─── SERVER OFFLINE NOTICE ─── */}
      {serverStatus === 'offline' && !error && (
        <div className="alert alert-info">
          <div className="alert-title">🔌 Connection Guide</div>
          <div>
            The ElectricFlow backend server is currently offline or unreachable.
            To power predictions, please start your Spring Boot application by executing
            <code>./mvnw spring-boot:run</code> in the <code>Backend/energy_forecasting</code> directory.
          </div>
        </div>
      )}

      {/* ─── ERROR BANNER ─── */}
      {error && (
        <div className="alert alert-error">
          <div className="alert-title">⚠️ Forecasting Error</div>
          <div>{error}</div>
        </div>
      )}

      {/* ─── LOADING SKELETON STATE ─── */}
      {loading && (
        <div className="skeleton-wrapper">
          <div className="kpi-grid">
            <div className="skeleton-card"></div>
            <div className="skeleton-card"></div>
            <div className="skeleton-card"></div>
            <div className="skeleton-card"></div>
          </div>
          <div className="skeleton-chart"></div>
        </div>
      )}

      {/* ─── EMPTY STATE ─── */}
      {!loading && forecastData.length === 0 && !error && (
        <div style={{ textAlign: 'center', padding: '60px 20px', backgroundColor: 'var(--bg-dark-card)', border: '1px solid var(--border-dark)', borderRadius: 'var(--border-radius)' }}>
          <span style={{ fontSize: '48px', display: 'block', marginBottom: '16px' }}>📅</span>
          <h2 style={{ marginBottom: '10px' }}>No Forecast Loaded</h2>
          <p style={{ color: 'var(--text-muted)', maxWidth: '500px', margin: '0 auto 20px' }}>
            Choose a date above or click one of the quick select buttons to calculate 24-hour smart demand and weather grids.
          </p>
          <button
            onClick={() => fetchForecast(targetDate)}
            className="btn-primary"
            style={{ margin: '0 auto' }}
          >
            Load Today's Forecast
          </button>
        </div>
      )}

      {/* ─── DASHBOARD RESULTS ─── */}
      {!loading && forecastData.length > 0 && (
        <div>
          {/* KPI GRID */}
          <div className="kpi-grid">
            <div className="kpi-card demand">
              <div>
                <p className="kpi-title">Peak Demand</p>
                <p className="kpi-value">{summary.peak} <span style={{ fontSize: '16px' }}>MW</span></p>
              </div>
              <div className="kpi-badge">At {summary.peakHour}:00 hrs</div>
            </div>

            <div className="kpi-card avg">
              <div>
                <p className="kpi-title">Avg Demand / Total</p>
                <p className="kpi-value">{summary.avg} <span style={{ fontSize: '16px' }}>MW</span></p>
              </div>
              <div className="kpi-badge">{summary.totalMWh} MWh Daily</div>
            </div>

            <div className="kpi-card temp">
              <div>
                <p className="kpi-title">Temperature Range</p>
                <p className="kpi-value">{summary.maxTemp}° <span style={{ fontSize: '16px', color: 'var(--text-muted)' }}>/ {summary.minTemp}°</span></p>
              </div>
              <div className="kpi-badge">Max/Min Celsius</div>
            </div>

            <div className="kpi-card humidity">
              <div>
                <p className="kpi-title">Avg Humidity</p>
                <p className="kpi-value">{summary.avgHumidity} <span style={{ fontSize: '16px' }}>%</span></p>
              </div>
              <div className="kpi-badge">System Comfort Level</div>
            </div>
          </div>

          {/* MAIN DASHBOARD CONTENT TABS */}
          <div className="dashboard-content">
            <div className="tabs-bar">
              <div className="tabs">
                <button
                  className={`tab-btn ${activeTab === 'chart' ? 'active' : ''}`}
                  onClick={() => setActiveTab('chart')}
                >
                  📈 Forecast Chart
                </button>
                <button
                  className={`tab-btn ${activeTab === 'insights' ? 'active' : ''}`}
                  onClick={() => setActiveTab('insights')}
                >
                  💡 AI Grid Insights
                </button>
                <button
                  className={`tab-btn ${activeTab === 'table' ? 'active' : ''}`}
                  onClick={() => setActiveTab('table')}
                >
                  📋 Detailed Data Grid
                </button>
              </div>

              <button onClick={downloadCSV} className="export-btn">
                📥 Export CSV
              </button>
            </div>

            {/* TAB PANELS */}

            {/* CHART TAB */}
            {activeTab === 'chart' && (
              <div className="tab-pane">
                <h3 className="pane-title">24-Hour Demand & Weather Co-Plot</h3>
                <div className="chart-container">
                  <ResponsiveContainer width="100%" height={400}>
                    <LineChart data={forecastData} margin={{ top: 10, right: 10, left: 0, bottom: 0 }}>
                      <defs>
                        <linearGradient id="colorDemandGlow" x1="0" y1="0" x2="0" y2="1">
                          <stop offset="5%" stopColor="var(--color-demand)" stopOpacity={0.2} />
                          <stop offset="95%" stopColor="var(--color-demand)" stopOpacity={0} />
                        </linearGradient>
                      </defs>
                      <CartesianGrid strokeDasharray="3 3" stroke="var(--border-dark)" />
                      <XAxis
                        dataKey="hour"
                        stroke="var(--text-muted)"
                        tickFormatter={(v) => `${v}:00`}
                        style={{ fontSize: '12px' }}
                      />
                      <YAxis
                        yAxisId="left"
                        stroke="var(--color-demand)"
                        style={{ fontSize: '12px' }}
                        tickFormatter={(v) => `${v} MW`}
                      />
                      <YAxis
                        yAxisId="right"
                        orientation="right"
                        stroke="var(--color-temp)"
                        style={{ fontSize: '12px' }}
                        tickFormatter={(v) => `${v}°C`}
                      />
                      <Tooltip content={<CustomTooltip />} />
                      <Legend verticalAlign="top" height={36} iconType="circle" />
                      <Line
                        yAxisId="left"
                        type="monotone"
                        dataKey="predictedDemand"
                        name="Electricity Demand (MW)"
                        stroke="var(--color-demand)"
                        strokeWidth={3}
                        activeDot={{ r: 8, strokeWidth: 0, fill: 'var(--color-demand)' }}
                        dot={false}
                      />
                      <Line
                        yAxisId="right"
                        type="monotone"
                        dataKey="predictedTemp"
                        name="Predicted Temp (°C)"
                        stroke="var(--color-temp)"
                        strokeWidth={2}
                        dot={false}
                      />
                    </LineChart>
                  </ResponsiveContainer>
                </div>
              </div>
            )}

            {/* AI INSIGHTS TAB */}
            {activeTab === 'insights' && (
              <div className="tab-pane">
                <h3 className="pane-title">Grid Operations & Weather Analysis</h3>
                <div className="insights-grid">
                  <div className="insight-block">
                    <h4>🔥 Peak Analysis</h4>
                    <div className="stat-row">
                      <span className="stat-label">Maximum Predicted Load</span>
                      <span className="stat-value" style={{ color: 'var(--color-demand)' }}>{summary.peak} MW</span>
                    </div>
                    <div className="stat-row">
                      <span className="stat-label">Peak Occurs At</span>
                      <span className="stat-value">{summary.peakHour}:00 Hours</span>
                    </div>
                    <div className="stat-row">
                      <span className="stat-label">Associated Temperature</span>
                      <span className="stat-value">
                        {forecastData[summary.peakHour]?.predictedTemp.toFixed(1)} °C
                      </span>
                    </div>
                    <div style={{ marginTop: '16px', fontSize: '13px', color: 'var(--text-muted)', lineHeight: '1.5' }}>
                      <strong>Operational Insight:</strong> Demand peaks in the late afternoon/evening hours.
                      Ensure ancillary backup peaking units are scheduled to synchronize with the grid starting from {Math.max(0, summary.peakHour - 2)}:00.
                    </div>
                  </div>

                  <div className="insight-block">
                    <h4>❄️ Base Load Analysis</h4>
                    <div className="stat-row">
                      <span className="stat-label">Minimum Predicted Load</span>
                      <span className="stat-value" style={{ color: 'var(--color-humidity)' }}>{summary.min} MW</span>
                    </div>
                    <div className="stat-row">
                      <span className="stat-label">Minimum Occurs At</span>
                      <span className="stat-value">{summary.minHour}:00 Hours</span>
                    </div>
                    <div className="stat-row">
                      <span className="stat-label">Total Daily Energy</span>
                      <span className="stat-value" style={{ color: 'var(--color-primary)' }}>{summary.totalMWh} MWh</span>
                    </div>
                    <div style={{ marginTop: '16px', fontSize: '13px', color: 'var(--text-muted)', lineHeight: '1.5' }}>
                      <strong>Operational Insight:</strong> The overnight baseload sits at {summary.min} MW.
                      Traditional steam/nuclear baseload plants should maintain steady generation while batteries or pumped storage can charge during low-demand hours.
                    </div>
                  </div>

                  <div className="insight-block">
                    <h4>⛅ Weather Impact</h4>
                    <div className="stat-row">
                      <span className="stat-label">Weather Correlation</span>
                      <span className="stat-value" style={{ color: 'var(--color-temp)' }}>Direct Positive</span>
                    </div>
                    <div className="stat-row">
                      <span className="stat-label">Peak Humidity Level</span>
                      <span className="stat-value">
                        {Math.max(...forecastData.map(d => d.predictedHumidity)).toFixed(1)} %
                      </span>
                    </div>
                    <div className="stat-row">
                      <span className="stat-label">Diurnal Temperature Swing</span>
                      <span className="stat-value">{(summary.maxTemp - summary.minTemp).toFixed(1)} °C</span>
                    </div>
                    <div style={{ marginTop: '16px', fontSize: '13px', color: 'var(--text-muted)', lineHeight: '1.5' }}>
                      <strong>Operational Insight:</strong> The ML model links temperature rises directly to increased cooling loads (HVAC). A temperature swing of {(summary.maxTemp - summary.minTemp).toFixed(1)}°C suggests moderate cooling activation requirements in peak hours.
                    </div>
                  </div>
                </div>
              </div>
            )}

            {/* TABLE TAB */}
            {activeTab === 'table' && (
              <div className="tab-pane">
                <h3 className="pane-title">24-Hour Forecasting Data Grid</h3>
                <div className="table-wrapper">
                  <table className="data-table">
                    <thead>
                      <tr>
                        <th>Hour</th>
                        <th>Temperature (°C)</th>
                        <th>Humidity (%)</th>
                        <th>Predicted Demand (MW)</th>
                      </tr>
                    </thead>
                    <tbody>
                      {forecastData.map((row) => (
                        <tr key={row.hour}>
                          <td style={{ fontWeight: '500' }}>{row.hour}:00</td>
                          <td>{row.predictedTemp.toFixed(1)} °C</td>
                          <td>{row.predictedHumidity.toFixed(1)} %</td>
                          <td style={{ fontWeight: '700', color: 'var(--color-demand)' }}>
                            {row.predictedDemand.toFixed(1)} MW
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
}

export default App;