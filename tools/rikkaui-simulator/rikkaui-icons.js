/* RikkaUI offline simulator — offline icon registry.
 * Mirrors RikkaUiIcons.kt / RikkaUiColorIcons.kt name normalization, sizing, aliases, 50 color icons.
 * Glyphs are self-contained inline SVG markup (no network / no external icon font).
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});

  const ICON_ALIASES = {
    'sunny': 'sun', 'clear': 'sun', 'clear-day': 'sun', 'clear-night': 'moon',
    'partly-cloudy': 'cloud-sun', 'partly-sunny': 'cloud-sun', 'mostly-sunny': 'cloud-sun',
    'mostly-cloudy': 'cloudy', 'overcast': 'cloudy', 'fog': 'cloud-fog', 'foggy': 'cloud-fog',
    'mist': 'cloud-fog', 'haze': 'cloud-fog', 'drizzle': 'cloud-drizzle', 'light-rain': 'cloud-drizzle',
    'rain': 'cloud-rain', 'rainy': 'cloud-rain', 'showers': 'cloud-rain', 'heavy-rain': 'cloud-rain-wind',
    'storm': 'cloud-lightning', 'thunderstorm': 'cloud-lightning', 'lightning': 'cloud-lightning',
    'snow': 'cloud-snow', 'snowy': 'cloud-snow', 'windy': 'wind', 'temperature': 'thermometer',
    'temp': 'thermometer', 'humidity': 'droplets', 'check-circle': 'circle-check',
    'check-circle-2': 'circle-check', 'alert-triangle': 'triangle-alert', 'warning': 'triangle-alert',
    'alert-circle': 'circle-alert', 'x-circle': 'circle-x', 'info-circle': 'info',
    'wristwatch': 'watch', 'home': 'house', 'unlock': 'lock-open', 'check-square': 'square-check',
    'bar-chart-2': 'bar-chart', 'bar-chart-3': 'bar-chart', 'chart-bar': 'bar-chart',
    'chart-column': 'bar-chart', 'chart-pie': 'pie-chart', 'medal': 'award',
  };
  const KEYWORD_FALLBACK = {
    'rain': 'cloud-rain', 'shower': 'cloud-rain', 'drizzle': 'cloud-drizzle', 'snow': 'cloud-snow',
    'storm': 'cloud-lightning', 'thunder': 'cloud-lightning', 'fog': 'cloud-fog', 'mist': 'cloud-fog',
    'haze': 'cloud-fog', 'sunny': 'sun', 'sun': 'sun', 'cloud': 'cloud', 'wind': 'wind',
    'temp': 'thermometer', 'chart': 'chart-line', 'graph': 'chart-line', 'warn': 'triangle-alert',
    'alert': 'triangle-alert', 'error': 'circle-alert', 'success': 'circle-check', 'check': 'circle-check',
  };

  const SUPPORTED_COLOR_NAMES = [
    'sun', 'moon', 'cloud-sun', 'cloud-moon', 'cloud', 'cloudy', 'cloud-fog',
    'cloud-drizzle', 'cloud-rain', 'cloud-rain-wind', 'cloud-lightning', 'cloud-snow', 'sunrise', 'sunset',
    'trophy', 'award', 'crown', 'sparkles', 'star', 'flame', 'zap', 'rocket', 'target', 'shield-check',
    'coins', 'wallet', 'banknote', 'trending-up', 'trending-down', 'pie-chart', 'bar-chart', 'gem',
    'compass', 'globe', 'map-pin', 'watch', 'clock', 'calendar', 'cpu', 'battery-charging', 'leaf', 'droplets',
    'circle-check', 'triangle-alert', 'circle-x', 'info', 'lightbulb', 'book-open', 'file-text', 'heart',
  ];
  const COLOR_NAMES_SET = new Set(SUPPORTED_COLOR_NAMES);
  const COLOR_MAP = {
    'sun': '#f59e0b', 'moon': '#6366f1', 'cloud-sun': '#f59e0b', 'cloud-moon': '#6366f1',
    'cloud': '#94a3b8', 'cloudy': '#94a3b8', 'cloud-fog': '#94a3b8', 'cloud-drizzle': '#38bdf8',
    'cloud-rain': '#3b82f6', 'cloud-rain-wind': '#3b82f6', 'cloud-lightning': '#eab308',
    'cloud-snow': '#60a5fa', 'sunrise': '#f97316', 'sunset': '#f97316',
    'trophy': '#eab308', 'award': '#eab308', 'crown': '#f59e0b', 'sparkles': '#a855f7',
    'star': '#eab308', 'flame': '#f97316', 'zap': '#eab308', 'rocket': '#ef4444', 'target': '#ef4444',
    'shield-check': '#22c55e', 'coins': '#eab308', 'wallet': '#16a34a', 'banknote': '#22c55e',
    'trending-up': '#16a34a', 'trending-down': '#ef4444', 'pie-chart': '#3b82f6', 'bar-chart': '#3b82f6',
    'gem': '#8b5cf6', 'compass': '#0ea5e9', 'globe': '#0ea5e9', 'map-pin': '#ef4444', 'watch': '#475569',
    'clock': '#475569', 'calendar': '#ef4444', 'cpu': '#6366f1', 'battery-charging': '#22c55e',
    'leaf': '#22c55e', 'droplets': '#0ea5e9', 'circle-check': '#22c55e', 'triangle-alert': '#f59e0b',
    'circle-x': '#ef4444', 'info': '#3b82f6', 'lightbulb': '#eab308', 'book-open': '#8b5cf6',
    'file-text': '#64748b', 'heart': '#ef4444',
  };

  const S = (body) => body;
  const ICON_PATHS = {
    'sun': S('<circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.42 1.42M17.66 17.66l1.41 1.41M2 12h2M20 12h2M4.93 19.07l1.42-1.42M17.66 6.34l1.41-1.41"/>'),
    'moon': S('<path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/>'),
    'cloud-sun': S('<path d="M12 2v2M4.93 4.93l1.42 1.42M20 12h2M19.07 4.93l-1.41 1.41"/><circle cx="12" cy="10" r="4"/><path d="M15.9 20H7a5 5 0 1 1 4.9-6h4a3 3 0 1 1 0 6z"/>'),
    'cloud-moon': S('<path d="M18 10a6 6 0 0 0-9.5-4.8A7 7 0 0 0 4 12a7 7 0 0 0 7 7h7a4 4 0 0 0 0-8h-.5z"/>'),
    'cloud': S('<path d="M17.5 19H9a7 7 0 1 1 6.71-9h1.79a4.5 4.5 0 1 1 0 9z"/>'),
    'cloudy': S('<path d="M17.5 19H9a7 7 0 1 1 6.71-9h1.79a4.5 4.5 0 1 1 0 9z"/><path d="M6 13a5 5 0 0 1 3-4.5"/>'),
    'cloud-fog': S('<path d="M4 15h16M6 19h12M8 11h9a4 4 0 0 0 0-8 6 6 0 0 0-11 2"/>'),
    'cloud-drizzle': S('<path d="M4 14.9A7 7 0 1 1 15.7 8h1.8a4.5 4.5 0 0 1 2.5 8.2"/><path d="M8 19v2M12 18v3M16 19v2"/>'),
    'cloud-rain': S('<path d="M4 14.9A7 7 0 1 1 15.7 8h1.8a4.5 4.5 0 0 1 2.5 8.2"/><path d="M8 19v2M12 19v2M16 19v2"/>'),
    'cloud-rain-wind': S('<path d="M4 14.9A7 7 0 1 1 15.7 8h1.8a4.5 4.5 0 0 1 2.5 8.2"/><path d="M8 19v2M12 19v2M9 22h9"/>'),
    'cloud-lightning': S('<path d="M6 16.3A5.5 5.5 0 0 1 7 5.6 7 7 0 0 1 20.5 9 4.5 4.5 0 0 1 19 18"/><path d="M13 12l-3 5h4l-3 5"/>'),
    'cloud-snow': S('<path d="M4 14.9A7 7 0 1 1 15.7 8h1.8a4.5 4.5 0 0 1 2.5 8.2"/><path d="M8 19h.01M12 19h.01M16 19h.01M9 22h.01M15 22h.01"/>'),
    'sunrise': S('<path d="M12 2v4M4.93 10.93l1.42 1.42M2 18h2M20 18h2M19.07 10.93l-1.41 1.42M22 22H2M8 6l4-4 4 4"/><path d="M16 18a4 4 0 0 0-8 0"/>'),
    'sunset': S('<path d="M12 10V2M8 6l4 4 4-4M4.93 10.93l1.42 1.42M2 18h2M20 18h2M19.07 10.93l-1.41 1.42M22 22H2"/><path d="M16 18a4 4 0 0 0-8 0"/>'),
    'wind': S('<path d="M17.7 7.7a2.5 2.5 0 1 1 1.8 4.3H2M9.6 4.6A2 2 0 1 1 11 8H2M12.6 19.4A2 2 0 1 0 14 16H2"/>'),
    'droplets': S('<path d="M7 16.3a4 4 0 0 0 8 0c0-2.5-4-7.3-4-7.3s-4 4.8-4 7.3zM16 13a4 4 0 0 0 8 0c0-2.5-4-7.3-4-7.3s-4 4.8-4 7.3z"/>'),
    'thermometer': S('<path d="M14 14.76V3.5a2.5 2.5 0 0 0-5 0v11.26a4.5 4.5 0 1 0 5 0z"/>'),
    'compass': S('<circle cx="12" cy="12" r="10"/><path d="M16.2 7.8l-2.1 6.3-6.3 2.1 2.1-6.3 6.3-2.1z"/>'),
    'globe': S('<circle cx="12" cy="12" r="10"/><path d="M2 12h20M12 2a15.3 15.3 0 0 1 0 20 15.3 15.3 0 0 1 0-20z"/>'),
    'map-pin': S('<path d="M20 10c0 6-8 12-8 12s-8-6-8-12a8 8 0 0 1 16 0z"/><circle cx="12" cy="10" r="3"/>'),
    'watch': S('<circle cx="12" cy="12" r="6"/><path d="M12 10v2l1 1M9 3h6l1 4H8l1-4zM8 17l-1 4h10l-1-4"/>'),
    'clock': S('<circle cx="12" cy="12" r="10"/><path d="M12 6v6l4 2"/>'),
    'calendar': S('<rect x="3" y="4" width="18" height="18" rx="2"/><path d="M16 2v4M8 2v4M3 10h18"/>'),
    'cpu': S('<rect x="4" y="4" width="16" height="16" rx="2"/><rect x="9" y="9" width="6" height="6"/><path d="M9 1v3M15 1v3M9 20v3M15 20v3M20 9h3M20 14h3M1 9h3M1 14h3"/>'),
    'battery-charging': S('<path d="M15 7h1a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2h-1M6 7H4a2 2 0 0 0-2 2v6a2 2 0 0 0 2 2h1M22 11v2"/><path d="M11 7l-2 4h4l-2 4"/>'),
    'leaf': S('<path d="M11 20A7 7 0 0 1 9.8 6.1C15.5 5 17 4.5 19 2c1 2 2 4.2 2 8 0 5.5-4.8 10-10 10zM2 21c0-3 1.9-6.9 5.5-9.5"/>'),
    'trophy': S('<path d="M6 9H4.5a2.5 2.5 0 0 1 0-5H6M18 9h1.5a2.5 2.5 0 0 0 0-5H18M4 22h16M10 14.7V17c0 .6-.4 1.1-1 1.3-1 .3-2 1.4-2 2.7M14 14.7V17c0 .6.4 1.1 1 1.3 1 .3 2 1.4 2 2.7M18 2H6v7a6 6 0 0 0 12 0V2z"/>'),
    'award': S('<circle cx="12" cy="8" r="6"/><path d="M15.5 13.5L17 22l-5-3-5 3 1.5-8.5"/>'),
    'crown': S('<path d="M2 18h20M4 18l-2-9 6 4 4-8 4 8 6-4-2 9H4z"/>'),
    'sparkles': S('<path d="M12 3l1.9 5.1L19 10l-5.1 1.9L12 17l-1.9-5.1L5 10l5.1-1.9L12 3zM19 3v4M17 5h4M5 17v4M3 19h4"/>'),
    'star': S('<path d="M12 2l3.1 6.3 6.9 1-5 4.9 1.2 6.8L12 17.8 5.8 21 7 14.2 2 9.3l6.9-1L12 2z"/>'),
    'flame': S('<path d="M8.5 14.5A2.5 2.5 0 0 0 11 12c0-1.38-.5-2-1-3-1.07-2.14-.22-4.05 2-6 .5 2.5 2 4.9 4 6.5 2 1.6 3 3.5 3 5.5a7 7 0 1 1-14 0c0-1.15.43-2.29 1-3a2.5 2.5 0 0 0 2.5 2.5z"/>'),
    'zap': S('<path d="M13 2L3 14h9l-1 8 10-12h-9l1-8z"/>'),
    'rocket': S('<path d="M4.5 16.5c-1.5 1.26-2 5-2 5s3.74-.5 5-2c.71-.84.7-2.13-.09-2.91a2.18 2.18 0 0 0-2.91-.09zM12 15l-3-3a22 22 0 0 1 2-3.95A12.88 12.88 0 0 1 22 2c0 2.72-.78 7.5-6 11a22.35 22.35 0 0 1-4 2zM9 12H4s.55-3.03 2-4c1.62-1.08 5 0 5 0M12 15v5s3.03-.55 4-2c1.08-1.62 0-5 0-5"/>'),
    'target': S('<circle cx="12" cy="12" r="10"/><circle cx="12" cy="12" r="6"/><circle cx="12" cy="12" r="2"/>'),
    'shield-check': S('<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/><path d="M9 12l2 2 4-4"/>'),
    'coins': S('<circle cx="8" cy="8" r="6"/><path d="M18.09 10.37A6 6 0 1 1 10.34 18M7 6h1v4M16.71 13.88l.7.71-2.82 2.82"/>'),
    'wallet': S('<path d="M19 7V4a1 1 0 0 0-1-1H5a2 2 0 0 0 0 4h15a1 1 0 0 1 1 1v4h-3a2 2 0 0 0 0 4h3a1 1 0 0 0 1-1v-2a1 1 0 0 0-1-1M3 5v14a2 2 0 0 0 2 2h15a1 1 0 0 0 1-1v-4"/>'),
    'banknote': S('<rect x="2" y="6" width="20" height="12" rx="2"/><circle cx="12" cy="12" r="2"/><path d="M6 12h.01M18 12h.01"/>'),
    'trending-up': S('<path d="M22 7l-8.5 8.5-5-5L2 17"/><path d="M16 7h6v6"/>'),
    'trending-down': S('<path d="M22 17l-8.5-8.5-5 5L2 7"/><path d="M16 17h6v-6"/>'),
    'pie-chart': S('<path d="M21.21 15.89A10 10 0 1 1 8 2.83"/><path d="M22 12A10 10 0 0 0 12 2v10z"/>'),
    'bar-chart': S('<path d="M12 20V10M18 20V4M6 20v-4"/>'),
    'gem': S('<path d="M6 3h12l4 6-10 13L2 9l4-6zM11 3L8 9l4 13 4-13-3-6M2 9h20"/>'),
    'circle-check': S('<circle cx="12" cy="12" r="10"/><path d="M9 12l2 2 4-4"/>'),
    'circle-alert': S('<circle cx="12" cy="12" r="10"/><path d="M12 8v4M12 16h.01"/>'),
    'triangle-alert': S('<path d="M10.29 3.86L1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71-3L13.71 3.86a2 2 0 0 0-3.42 0z"/><path d="M12 9v4M12 17h.01"/>'),
    'circle-x': S('<circle cx="12" cy="12" r="10"/><path d="M15 9l-6 6M9 9l6 6"/>'),
    'info': S('<circle cx="12" cy="12" r="10"/><path d="M12 16v-4M12 8h.01"/>'),
    'lightbulb': S('<path d="M9 18h6M10 22h4M15.09 14c.18-.98.65-1.74 1.41-2.5A4.65 4.65 0 0 0 18 8 6 6 0 0 0 6 8c0 1 .23 2.23 1.5 3.5A4.61 4.61 0 0 1 8.91 14"/>'),
    'book-open': S('<path d="M2 3h6a4 4 0 0 1 4 4v14a3 3 0 0 0-3-3H2zM22 3h-6a4 4 0 0 0-4 4v14a3 3 0 0 1 3-3h7z"/>'),
    'file-text': S('<path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7l-5-5z"/><path d="M14 2v4a2 2 0 0 0 2 2h4M16 13H8M16 17H8M10 9H8"/>'),
    'heart': S('<path d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z"/>'),
    'arrow-right': S('<path d="M5 12h14M12 5l7 7-7 7"/>'),
    'arrow-left': S('<path d="M19 12H5M12 19l-7-7 7-7"/>'),
    'arrow-up': S('<path d="M12 19V5M5 12l7-7 7 7"/>'),
    'arrow-down': S('<path d="M12 5v14M19 12l-7 7-7-7"/>'),
    'arrow-up-right': S('<path d="M7 17L17 7M7 7h10v10"/>'),
    'chevron-right': S('<path d="M9 18l6-6-6-6"/>'),
    'chevron-left': S('<path d="M15 18l-6-6 6-6"/>'),
    'chevron-down': S('<path d="M6 9l6 6 6-6"/>'),
    'chevron-up': S('<path d="M18 15l-6-6-6 6"/>'),
    'chevrons-up-down': S('<path d="M7 15l5 5 5-5M7 9l5-5 5 5"/>'),
    'check': S('<path d="M20 6L9 17l-5-5"/>'),
    'x': S('<path d="M18 6L6 18M6 6l12 12"/>'),
    'plus': S('<path d="M12 5v14M5 12h14"/>'),
    'minus': S('<path d="M5 12h14"/>'),
    'rotate-ccw': S('<path d="M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/><path d="M3 3v5h5"/>'),
    'rotate-cw': S('<path d="M21 12a9 9 0 1 1-9-9 9.75 9.75 0 0 1 6.74 2.74L21 8"/><path d="M21 3v5h-5"/>'),
    'refresh-cw': S('<path d="M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8M21 3v5h-5M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16M8 16H3v5"/>'),
    'play': S('<path d="M5 3l14 9-14 9V3z"/>'),
    'pause': S('<path d="M6 4h4v16H6zM14 4h4v16h-4z"/>'),
    'fast-forward': S('<path d="M13 19l9-7-9-7v14zM2 19l9-7-9-7v14z"/>'),
    'layers': S('<path d="M12 2L2 7l10 5 10-5-10-5zM2 17l10 5 10-5M2 12l10 5 10-5"/>'),
    'activity': S('<path d="M22 12h-4l-3 9L9 3l-3 9H2"/>'),
    'chart-line': S('<path d="M3 3v18h18M7 16l4-4 4 4 5-6"/>'),
    'chart-column': S('<path d="M3 3v18h18M8 17v-5M13 17V9M18 17V5"/>'),
    'search': S('<circle cx="11" cy="11" r="8"/><path d="M21 21l-4.35-4.35"/>'),
    'settings': S('<circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.85 1 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/>'),
    'sliders-horizontal': S('<path d="M4 5h10M18 5h2M4 12h2M10 12h10M4 19h12M20 19h0M14 3v4M6 10v4M16 17v4"/>'),
    'filter': S('<path d="M22 3H2l8 9.46V19l4 2v-8.54L22 3z"/>'),
    'tag': S('<path d="M20.59 13.41l-7.17 7.17a2 2 0 0 1-2.83 0L2 12V2h10l8.59 8.59a2 2 0 0 1 0 2.82z"/><circle cx="7" cy="7" r="1"/>'),
    'hash': S('<path d="M4 9h16M4 15h16M10 3L8 21M16 3l-2 18"/>'),
    'key': S('<path d="M21 2l-2 2M15.5 7.5l3 3L22 7l-3-3M11 11a5 5 0 1 1-7 7 5 5 0 0 1 7-7zM11 11l8.5 8.5"/>'),
    'lock': S('<rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/>'),
    'lock-open': S('<rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 9.9-1"/>'),
    'link': S('<path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/>'),
    'external-link': S('<path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6M15 3h6v6M10 14L21 3"/>'),
    'copy': S('<rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/>'),
    'download': S('<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4M7 10l5 5 5-5M12 15V3"/>'),
    'upload': S('<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4M17 8l-5-5-5 5M12 3v12"/>'),
    'share-2': S('<circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><path d="M8.59 13.51l6.83 3.98M15.41 6.51l-6.82 3.98"/>'),
    'eye': S('<path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/>'),
    'eye-off': S('<path d="M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0-11-8-11-8a18.45 18.45 0 0 1 5.06-5.94M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1-2.16 3.19M1 1l22 22M14.12 14.12a3 3 0 1 1-4.24-4.24"/>'),
    'bell': S('<path d="M18 8a6 6 0 0 0-12 0c0 7-3 9-3 9h18s-3-2-3-9M13.73 21a2 2 0 0 1-3.46 0"/>'),
    'mail': S('<rect x="2" y="4" width="20" height="16" rx="2"/><path d="M22 6l-10 7L2 6"/>'),
    'send': S('<path d="M22 2L11 13M22 2l-7 20-4-9-9-4 20-7z"/>'),
    'user': S('<path d="M20 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/>'),
    'users': S('<path d="M17 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M23 21v-2a4 4 0 0 0-3-3.87M16 3.13a4 4 0 0 1 0 7.75"/>'),
    'house': S('<path d="M3 9l9-7 9 7v11a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/><path d="M9 22V12h6v10"/>'),
    'building': S('<rect x="4" y="2" width="16" height="20" rx="2"/><path d="M9 22v-4h6v4M8 6h.01M16 6h.01M12 6h.01M8 10h.01M16 10h.01M12 10h.01M8 14h.01M16 14h.01M12 14h.01"/>'),
    'car': S('<path d="M5 17h14M5 17a2 2 0 1 0 0-4 2 2 0 0 0 0 4zM19 17a2 2 0 1 0 0-4 2 2 0 0 0 0 4zM3 13l1.5-5A2 2 0 0 1 6.4 6.7h11.2a2 2 0 0 1 1.9 1.3L21 13v4H3v-4z"/>'),
    'plane': S('<path d="M17.8 19.2L16 11l3.5-3.5C21 6 21.5 4 21 3c-1-.5-3 0-4.5 1.5L13 8 4.8 6.2c-.5-.1-.9.1-1.1.5l-.3.5c-.2.5-.1 1 .3 1.3L9 12l-2 3H4l-1 1 3 2 2 3 1-1v-3l3-2 3.5 5.3c.3.4.8.5 1.3.3l.5-.2c.4-.3.6-.7.5-1.2z"/>'),
    'train-front': S('<rect x="4" y="3" width="16" height="16" rx="2"/><path d="M4 11h16M12 3v8M8 19l-2 3M16 19l2 3M8 15h.01M16 15h.01"/>'),
    'ship': S('<path d="M2 21c.6.5 1.2 1 2.5 1 2.5 0 2.5-2 5-2s2.5 2 5 2 2.5-2 5-2c1.3 0 1.9.5 2.5 1M19.38 20A11.6 11.6 0 0 0 21 14l-9-4-9 4c0 2.9.94 5.34 2.81 7.76M19 13V7a2 2 0 0 0-2-2H7a2 2 0 0 0-2 2v6M12 10V3M9 3h6"/>'),
    'bike': S('<circle cx="5.5" cy="17.5" r="3.5"/><circle cx="18.5" cy="17.5" r="3.5"/><circle cx="15" cy="5" r="1"/><path d="M12 17.5V14l-3-3 4-3 2 3h2"/>'),
    'footprints': S('<path d="M4 16v-2.38C4 11.5 2.97 10.5 3 8c.03-2.72 1.49-6 4.5-6C9.37 2 10 3.8 10 5.5c0 3.11-2 5.66-2 8.68V16a2 2 0 1 1-4 0zM20 20v-2.38c0-2.12 1.03-3.12 1-5.62-.03-2.72-1.49-6-4.5-6C14.63 6 14 7.8 14 9.5c0 3.11 2 5.66 2 8.68V20a2 2 0 1 0 4 0z"/>'),
    'navigation': S('<path d="M3 11l19-9-9 19-2-8-8-2z"/>'),
    'flag': S('<path d="M4 15s1-1 4-1 5 2 8 2 4-1 4-1V3s-1 1-4 1-5-2-8-2-4 1-4 1zM4 22v-7"/>'),
    'bookmark': S('<path d="M19 21l-7-5-7 5V5a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2z"/>'),
    'pin': S('<path d="M12 17v5M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16h14v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z"/>'),
    'trees': S('<path d="M10 10v.2A3 3 0 0 1 8.9 16H5a3 3 0 0 1-1-5.8V10a3 3 0 0 1 6 0zM7 16v6M13 19v3M12 19h8.3a1 1 0 0 0 .7-1.7L18 14h.3a1 1 0 0 0 .7-1.7L16 9h.2a1 1 0 0 0 .8-1.6L13 2l-4 5.4a1 1 0 0 0 .8 1.6H10l-2.9 3.3a1 1 0 0 0 .7 1.7h.3L6 17.3a1 1 0 0 0 .7 1.7H12"/>'),
    'mountain': S('<path d="M8 3l4 8 5-5 5 15H2L8 3z"/>'),
    'waves': S('<path d="M2 6c.6.5 1.2 1 2.5 1C7 7 7 5 9.5 5s2.5 2 5 2 2.5-2 5-2c1.3 0 1.9.5 2.5 1M2 12c.6.5 1.2 1 2.5 1 2.5 0 2.5-2 5-2s2.5 2 5 2 2.5-2 5-2c1.3 0 1.9.5 2.5 1M2 18c.6.5 1.2 1 2.5 1 2.5 0 2.5-2 5-2s2.5 2 5 2 2.5-2 5-2c1.3 0 1.9.5 2.5 1"/>'),
    'snowflake': S('<path d="M12 2v20M2 12h20M4.93 4.93l14.14 14.14M19.07 4.93L4.93 19.07M12 6l-2-2M12 6l2-2M12 18l-2 2M12 18l2 2M6 12l-2-2M6 12l-2 2M18 12l2-2M18 12l2 2"/>'),
    'music': S('<path d="M9 18V5l12-2v13M9 9l12-2"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/>'),
    'volume-2': S('<path d="M11 5L6 9H2v6h4l5 4V5zM15.54 8.46a5 5 0 0 1 0 7.07M19.07 4.93a10 10 0 0 1 0 14.14"/>'),
    'camera': S('<path d="M23 19a2 2 0 0 1-2 2H3a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h4l2-3h6l2 3h4a2 2 0 0 1 2 2z"/><circle cx="12" cy="13" r="4"/>'),
    'image': S('<rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="8.5" cy="8.5" r="1.5"/><path d="M21 15l-5-5L5 21"/>'),
    'video': S('<path d="M23 7l-7 5 7 5V7z"/><rect x="1" y="5" width="15" height="14" rx="2"/>'),
    'mic': S('<path d="M12 1a3 3 0 0 0-3 3v8a3 3 0 0 0 6 0V4a3 3 0 0 0-3-3zM19 10v2a7 7 0 0 1-14 0v-2M12 19v4M8 23h8"/>'),
    'headphones': S('<path d="M3 18v-6a9 9 0 0 1 18 0v6M21 19a2 2 0 0 1-2 2h-1a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2h3zM3 19a2 2 0 0 0 2 2h1a2 2 0 0 0 2-2v-3a2 2 0 0 0-2-2H3z"/>'),
    'phone': S('<path d="M22 16.92v3a2 2 0 0 1-2.18 2 19.79 19.79 0 0 1-8.63-3.07 19.5 19.5 0 0 1-6-6 19.79 19.79 0 0 1-3.07-8.67A2 2 0 0 1 4.11 2h3a2 2 0 0 1 2 1.72 12.84 12.84 0 0 0 .7 2.81 2 2 0 0 1-.45 2.11L8.09 9.91a16 16 0 0 0 6 6l1.27-1.27a2 2 0 0 1 2.11-.45 12.84 12.84 0 0 0 2.81.7A2 2 0 0 1 22 16.92z"/>'),
    'smartphone': S('<rect x="5" y="2" width="14" height="20" rx="2"/><path d="M12 18h.01"/>'),
    'laptop': S('<path d="M20 16V7a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v9m16 0H4m16 0l1.28 2.55a1 1 0 0 1-.9 1.45H3.62a1 1 0 0 1-.9-1.45L4 16"/>'),
    'monitor': S('<rect x="2" y="3" width="20" height="14" rx="2"/><path d="M8 21h8M12 17v4"/>'),
    'terminal': S('<path d="M4 17l6-6-6-6M12 19h8"/>'),
    'code': S('<path d="M16 18l6-6-6-6M8 6l-6 6 6 6"/>'),
    'braces': S('<path d="M8 3H7a2 2 0 0 0-2 2v5a2 2 0 0 1-2 2 2 2 0 0 1 2 2v5c0 1.1.9 2 2 2h1M16 21h1a2 2 0 0 0 2-2v-5c0-1.1.9-2 2-2a2 2 0 0 1-2-2V5a2 2 0 0 0-2-2h-1"/>'),
    'database': S('<ellipse cx="12" cy="5" rx="9" ry="3"/><path d="M21 12c0 1.66-4 3-9 3s-9-1.34-9-3M3 5v14c0 1.66 4 3 9 3s9-1.34 9-3V5"/>'),
    'server': S('<rect x="2" y="2" width="20" height="8" rx="2"/><rect x="2" y="14" width="20" height="8" rx="2"/><path d="M6 6h.01M6 18h.01"/>'),
    'wifi': S('<path d="M5 12.55a11 11 0 0 1 14.08 0M1.42 9a16 16 0 0 1 21.16 0M8.53 16.11a6 6 0 0 1 6.95 0M12 20h.01"/>'),
    'bluetooth': S('<path d="M6.5 6.5l11 11L12 23V1l5.5 5.5-11 11"/>'),
    'utensils': S('<path d="M3 2v7c0 1.1.9 2 2 2h4a2 2 0 0 0 2-2V2M7 2v20M21 15V2a5 5 0 0 0-5 5v6c0 1.1.9 2 2 2h3zm0 0v7"/>'),
    'coffee': S('<path d="M18 8h1a4 4 0 0 1 0 8h-1M2 8h16v9a4 4 0 0 1-4 4H6a4 4 0 0 1-4-4V8zM6 1v3M10 1v3M14 1v3"/>'),
    'cookie': S('<path d="M12 2a10 10 0 1 0 10 10 4 4 0 0 1-5-5 4 4 0 0 1-5-5"/><path d="M8.5 8.5h.01M16 15.5h.01M12 12h.01M11 19h.01M19 11h.01"/>'),
    'wheat': S('<path d="M2 22l10-10M16 8l-1.5 1.5M10 14l-1.5 1.5M4 8l4 4M8 4l4 4M15 13l1.5-1.5M18 6l2 2M6 18l2 2"/>'),
    'apple': S('<path d="M12 20.94c1.5 0 2.75 1.06 4 1.06 3 0 6-8 6-12.22A4.91 4.91 0 0 0 17 5c-2.22 0-4 1.44-5 2-1-.56-2.78-2-5-2a4.9 4.9 0 0 0-5 4.78C2 14 5 22 8 22c1.25 0 2.5-1.06 4-1.06z"/><path d="M10 2c1 .5 2 2 2 5"/>'),
    'shopping-cart': S('<circle cx="9" cy="21" r="1"/><circle cx="20" cy="21" r="1"/><path d="M1 1h4l2.68 13.39a2 2 0 0 0 2 1.61h9.72a2 2 0 0 0 2-1.61L23 6H6"/>'),
    'shopping-bag': S('<path d="M6 2L3 6v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2V6l-3-4zM3 6h18M16 10a4 4 0 0 1-8 0"/>'),
    'credit-card': S('<rect x="1" y="4" width="22" height="16" rx="2"/><path d="M1 10h22"/>'),
    'package': S('<path d="M16.5 9.4l-9-5.19M21 16V8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73l7 4a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16z"/><path d="M3.27 6.96L12 12.01l8.73-5.05M12 22.08V12"/>'),
    'gift': S('<path d="M20 12v10H4V12M2 7h20v5H2zM12 22V7M12 7H7.5a2.5 2.5 0 0 1 0-5C11 2 12 7 12 7zM12 7h4.5a2.5 2.5 0 0 0 0-5C13 2 12 7 12 7z"/>'),
    'briefcase': S('<rect x="2" y="7" width="20" height="14" rx="2"/><path d="M16 21V5a2 2 0 0 0-2-2h-4a2 2 0 0 0-2 2v16"/>'),
    'graduation-cap': S('<path d="M22 10L12 5 2 10l10 5 10-5zM6 12v5c3 3 9 3 12 0v-5"/>'),
    'flask-conical': S('<path d="M10 2v7.31M14 9.3V1.99M8.5 2h7M14 9.3a6.5 6.5 0 1 1-4 0M5.52 16h12.96"/>'),
    'microscope': S('<path d="M6 18h8M3 22h18M14 22a7 7 0 1 0 0-14h-1M9 14h2M9 12a2 2 0 0 1-2-2V6h6v4a2 2 0 0 1-2 2zM12 6V3a1 1 0 0 0-1-1H9a1 1 0 0 0-1 1v3"/>'),
    'orbit': S('<circle cx="12" cy="12" r="3"/><circle cx="19" cy="5" r="2"/><circle cx="5" cy="19" r="2"/><path d="M10.4 21.9a10 10 0 0 0 9.941-15.416M13.5 2.1a10 10 0 0 0-9.841 15.416"/>'),
    'atom': S('<circle cx="12" cy="12" r="1"/><path d="M20.2 20.2c2.04-2.03.02-7.36-4.5-11.9-4.54-4.52-9.87-6.54-11.9-4.5-2.04 2.03-.02 7.36 4.5 11.9 4.54 4.52 9.87 6.54 11.9 4.5zM15.7 15.7c4.52-4.54 6.54-9.87 4.5-11.9-2.03-2.04-7.36-.02-11.9 4.5-4.52 4.54-6.54 9.87-4.5 11.9 2.03 2.04 7.36.02 11.9-4.5z"/>'),
    'dna': S('<path d="M2 15c6.667-6 13.333 0 20-6M9 22c1.798-1.998 2.518-3.995 2.807-5.993M15 2c-1.798 1.998-2.518 3.995-2.807 5.993M17 6l-2.5-2.5M14 8l-1-1M7 18l2.5 2.5M10 16l1 1M7 21l3-3M21 3l-3 3"/>'),
    'stethoscope': S('<path d="M4.8 2.3A.3.3 0 1 0 5 2H4a2 2 0 0 0-2 2v5a6 6 0 0 0 12 0V4a2 2 0 0 0-2-2h-1a.2.2 0 1 0 .3.3M8 15v1a6 6 0 0 0 12 0v-4"/><circle cx="20" cy="10" r="2"/>'),
    'pill': S('<path d="M10.5 20.5a7.07 7.07 0 0 1-10-10l10-10a7.07 7.07 0 0 1 10 10l-10 10zM8.5 8.5l7 7"/>'),
    'dumbbell': S('<path d="M6.5 6.5l11 11M21 21l-1-1M3 3l1 1M18 22l4-4M2 6l4-4M3 10l7-7M14 21l7-7"/>'),
    'mouse-pointer-click': S('<path d="M9 9l5 12 1.8-5.2L21 14 9 9zM6 6l-3-3M3 8l-2 1M8 3l1-2M3 14h2M14 3v2M6 3l-2-2"/>'),
    'hand': S('<path d="M18 11V6a2 2 0 0 0-4 0v5M14 10V4a2 2 0 0 0-4 0v6M10 10.5V6a2 2 0 0 0-4 0v8M18 8a2 2 0 1 1 4 0v6a8 8 0 0 1-8 8h-2c-2.8 0-4.5-.86-5.99-2.34l-3.6-3.6a2 2 0 0 1 2.83-2.82L7 15"/>'),
    'crosshair': S('<circle cx="12" cy="12" r="10"/><path d="M22 12h-4M6 12H2M12 6V2M12 22v-4"/>'),
    'git-branch': S('<path d="M6 3v12M18 9a3 3 0 1 0 0-6 3 3 0 0 0 0 6zM6 21a3 3 0 1 0 0-6 3 3 0 0 0 0 6zM18 9a9 9 0 0 1-9 9"/>'),
    'network': S('<rect x="9" y="2" width="6" height="6" rx="1"/><rect x="2" y="16" width="6" height="6" rx="1"/><rect x="16" y="16" width="6" height="6" rx="1"/><path d="M12 8v4M6 16v-2h12v2"/>'),
    'grid-3x3': S('<rect x="3" y="3" width="18" height="18" rx="2"/><path d="M3 9h18M3 15h18M9 3v18M15 3v18"/>'),
    'table': S('<rect x="3" y="3" width="18" height="18" rx="2"/><path d="M3 9h18M3 15h18M9 3v18"/>'),
    'list': S('<path d="M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01"/>'),
    'square-check': S('<path d="M9 11l3 3L22 4"/><path d="M21 12v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11"/>'),
    'toggle-left': S('<rect x="1" y="5" width="22" height="14" rx="7"/><circle cx="8" cy="12" r="3"/>'),
    'wrench': S('<path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z"/>'),
    'hammer': S('<path d="M15 12l-8.5 8.5c-.83.83-2.17.83-3 0 0 0 0 0 0 0a2.12 2.12 0 0 1 0-3L12 9M17.64 15L22 10.64M20.91 11.7l-1.25-1.25c-.6-.6-.93-1.4-.93-2.25v-.86L16.01 4.6a5.56 5.56 0 0 0-3.94-1.64H9l.92.82A6.18 6.18 0 0 1 12 8.4v1.56l2 2h2.47l2.26 1.91"/>'),
    'palette': S('<circle cx="13.5" cy="6.5" r=".5"/><circle cx="17.5" cy="10.5" r=".5"/><circle cx="8.5" cy="7.5" r=".5"/><circle cx="6.5" cy="12.5" r=".5"/><path d="M12 2C6.5 2 2 6.5 2 12s4.5 10 10 10c.926 0 1.648-.746 1.648-1.688 0-.437-.18-.835-.437-1.125-.29-.289-.438-.652-.438-1.125a1.64 1.64 0 0 1 1.668-1.668h1.996c3.051 0 5.555-2.503 5.555-5.554C21.965 6.012 17.461 2 12 2z"/>'),
    'pen': S('<path d="M12 19l7-7 3 3-7 7-3-3zM18 13l-1.5-7.5L2 2l3.5 14.5L13 18l5-5zM2 2l7.586 7.586"/><circle cx="11" cy="11" r="2"/>'),
    'trash-2': S('<path d="M3 6h18M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2M10 11v6M14 11v6"/>'),
    'folder': S('<path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z"/>'),
    'clipboard-list': S('<rect x="8" y="2" width="8" height="4" rx="1"/><path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2M12 11h4M12 16h4M8 11h.01M8 16h.01"/>'),
    'circle-dot': S('<circle cx="12" cy="12" r="10"/><circle cx="12" cy="12" r="1"/>'),
    'dollar-sign': S('<path d="M12 1v22M17 5H9.5a3.5 3.5 0 0 0 0 7h5a3.5 3.5 0 0 1 0 7H6"/>'),
    'scale': S('<path d="M12 3v18M7 21h10M5 7l7-3 7 3M5 7l-3 7a4 4 0 0 0 8 0L5 7zM19 7l-3 7a4 4 0 0 0 8 0l-3-7z"/>'),
    'ruler': S('<path d="M21.3 15.3a2.4 2.4 0 0 1 0 3.4l-2.6 2.6a2.4 2.4 0 0 1-3.4 0L2.7 8.7a2.41 2.41 0 0 1 0-3.4l2.6-2.6a2.41 2.41 0 0 1 3.4 0zM14.5 12.5l2-2M11.5 9.5l2-2M8.5 6.5l2-2M17.5 15.5l2-2"/>'),
    'gauge': S('<path d="M12 14l4-4M3.34 19a10 10 0 1 1 17.32 0"/>'),
    'timer': S('<path d="M10 2h4M12 14l3-3"/><circle cx="12" cy="14" r="8"/>'),
    'hourglass': S('<path d="M5 22h14M5 2h14M17 22v-4.172a2 2 0 0 0-.586-1.414L12 12l-4.414 4.414A2 2 0 0 0 7 17.828V22M7 2v4.172a2 2 0 0 0 .586 1.414L12 12l4.414-4.414A2 2 0 0 0 17 6.172V2"/>'),
    'filter': S('<path d="M22 3H2l8 9.46V19l4 2v-8.54L22 3z"/>'),
    'sunrise': S('<path d="M12 2v4M4.93 10.93l1.42 1.42M2 18h2M20 18h2M19.07 10.93l-1.41 1.42M22 22H2M8 6l4-4 4 4"/><path d="M16 18a4 4 0 0 0-8 0"/>'),
    'file-code': S('<path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7l-5-5zM14 2v4a2 2 0 0 0 2 2h4M10 13l-2 2 2 2M14 13l2 2-2 2"/>'),
  };
  const GENERIC_PATH = S('<circle cx="12" cy="12" r="9"/><path d="M8 12h8M12 8v8"/>');

  function normalizeName(raw) {
    const input = raw == null ? null : String(raw).trim();
    if (!input) return null;
    let stripped = input
      .replace(/^[a-z0-9_-]+:/i, '')
      .replace(/Icon$/, '')
      .replace(/([a-z0-9])([A-Z])/g, '$1-$2')
      .replace(/[_\s]+/g, '-')
      .toLowerCase();
    return ICON_ALIASES[stripped] || stripped;
  }
  function resolveSizeDp(sizeProp) {
    const s = sizeProp == null ? null : String(sizeProp).trim().toLowerCase();
    if (s === 'xs') return 12;
    if (s === 'sm') return 14;
    if (s === 'md' || s == null || s === '') return 16;
    if (s === 'lg') return 22;
    if (s === 'xl') return 26;
    if (s === '2xl') return 34;
    if (s === '3xl') return 42;
    const n = parseFloat(s);
    if (Number.isFinite(n)) return Math.max(10, Math.min(64, n));
    return 16;
  }
  function resolveIcon(rawName) {
    const canonical = normalizeName(rawName);
    if (canonical == null) return null;
    let key = canonical;
    if (!ICON_PATHS[key]) {
      const parts = key.split('-').filter((p) => p.length >= 3);
      for (const part of parts) {
        if (KEYWORD_FALLBACK[part] && ICON_PATHS[KEYWORD_FALLBACK[part]]) {
          key = KEYWORD_FALLBACK[part];
          break;
        }
      }
    }
    if (!ICON_PATHS[key]) {
      const parts = key.split('-').filter((p) => p.length >= 3);
      const found = parts.find((p) => ICON_PATHS[p]);
      if (found) key = found;
    }
    const hasSpecific = !!ICON_PATHS[key];
    const path = hasSpecific ? ICON_PATHS[key] : GENERIC_PATH;
    return {
      canonical,
      key,
      path,
      colorIcon: COLOR_NAMES_SET.has(canonical),
      color: COLOR_MAP[canonical] || null,
      specific: hasSpecific,
    };
  }
  function svgMarkup(rawName, opts = {}) {
    const ic = resolveIcon(rawName);
    if (!ic) return '';
    const size = opts.size || 16;
    const color = opts.color || (opts.useColor && ic.color ? ic.color : 'currentColor');
    return '<svg class="rk-icon-svg' + (ic.colorIcon && opts.useColor ? ' rk-icon-color' : '') +
      '" width="' + size + '" height="' + size + '" viewBox="0 0 24 24" fill="none" stroke="' + color +
      '" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' + ic.path + '</svg>';
  }

  NS.Icons = {
    SUPPORTED_COLOR_NAMES,
    ICON_ALIASES,
    normalizeName,
    resolveSizeDp,
    resolveIcon,
    svgMarkup,
  };
  if (typeof module !== 'undefined' && module.exports) module.exports = NS;
})(typeof globalThis !== 'undefined' ? globalThis : this);
