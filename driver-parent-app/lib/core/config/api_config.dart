class ApiConfig {
  /// Base URL for the LoginBus Spring Boot backend.
  /// Defaults to localhost for local development.
  /// Override at build time using --dart-define=API_BASE_URL=<url>.
  /// Localhost requires a local runtime or an adb reverse tunnel
  /// when testing on an Android device.
  static const String baseUrl = String.fromEnvironment(
    'API_BASE_URL',
    defaultValue: 'http://localhost:8080',
  );
}