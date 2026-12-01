package org.maplibre.navigation.android.navigation.ui.v5;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Parcelable;
import android.preference.PreferenceManager;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import org.maplibre.navigation.android.navigation.ui.v5.listeners.NavigationCustomViewBinder;
import org.maplibre.navigation.android.navigation.ui.v5.listeners.NavigationListener;
import org.maplibre.navigation.android.navigation.ui.v5.listeners.RouteListener;
import org.maplibre.navigation.core.models.DirectionsRoute;
import org.maplibre.android.camera.CameraPosition;
import org.maplibre.navigation.core.milestone.MilestoneEventListener;
import org.maplibre.navigation.core.navigation.MapLibreNavigationOptions;
import org.maplibre.navigation.core.navigation.NavigationConstants;
import org.maplibre.navigation.core.routeprogress.ProgressChangeListener;

/**
 * Serves as a launching point for the custom drop-in UI, {@link NavigationView}.
 * <p>
 * Demonstrates the proper setup and usage of the view, including all lifecycle methods.
 */
public class MapLibreNavigationActivity extends AppCompatActivity implements OnNavigationReadyCallback, NavigationListener {

  private static ProgressChangeListener customProgressChangeListener;
  private static MilestoneEventListener customMilestoneEventListener;
  private static NavigationListener customNavigationListener;
  private static RouteListener customRouteListener;

  public static void setCustomProgressChangeListener(ProgressChangeListener listener) {
    customProgressChangeListener = listener;
  }

  public static void setCustomMilestoneEventListener(MilestoneEventListener listener) {
    customMilestoneEventListener = listener;
  }

  public static void setCustomNavigationListener(NavigationListener listener) {
    customNavigationListener = listener;
  }

  public static void setCustomRouteListener(RouteListener listener) {
    customRouteListener = listener;
  }

  public static void clearCustomListeners() {
    customProgressChangeListener = null;
    customMilestoneEventListener = null;
    customNavigationListener = null;
    customRouteListener = null;
  }

  private NavigationView navigationView;

  @Override
  protected void onCreate(@Nullable Bundle savedInstanceState) {
    setTheme(androidx.appcompat.R.style.Theme_AppCompat_NoActionBar);
    super.onCreate(savedInstanceState);
    setContentView(R.layout.activity_navigation);
    navigationView = findViewById(R.id.navigationView);
    navigationView.onCreate(savedInstanceState);
    initialize();

    int containerId = getResources().getIdentifier("visteonDiagnosticsContainer", "id", getPackageName());
    if (customNavigationListener instanceof NavigationCustomViewBinder) {
      ((NavigationCustomViewBinder) customNavigationListener).onAttachNavigationView(navigationView);
      if (containerId != 0) {
        android.view.ViewGroup diagnosticsContainer = findViewById(containerId);
        if (diagnosticsContainer != null) {
          ((NavigationCustomViewBinder) customNavigationListener).onBindCustomView(diagnosticsContainer, this);
        }
      }
    }
  }

  @Override
  public void onStart() {
    super.onStart();
    navigationView.onStart();
  }

  @Override
  public void onResume() {
    super.onResume();
    navigationView.onResume();
  }

  @Override
  public void onLowMemory() {
    super.onLowMemory();
    navigationView.onLowMemory();
  }

  @Override
  public void onBackPressed() {
    // If the navigation view didn't need to do anything, call super
    if (!navigationView.onBackPressed()) {
      super.onBackPressed();
    }
  }

  @Override
  protected void onSaveInstanceState(Bundle outState) {
    navigationView.onSaveInstanceState(outState);
    super.onSaveInstanceState(outState);
  }

  @Override
  protected void onRestoreInstanceState(Bundle savedInstanceState) {
    super.onRestoreInstanceState(savedInstanceState);
    navigationView.onRestoreInstanceState(savedInstanceState);
  }

  @Override
  public void onPause() {
    super.onPause();
    navigationView.onPause();
  }

  @Override
  public void onStop() {
    super.onStop();
    navigationView.onStop();
  }

  @Override
  protected void onDestroy() {
    super.onDestroy();
    navigationView.onDestroy();
  }

  @Override
  public void onNavigationReady(boolean isRunning) {
    NavigationViewOptions.Builder options = NavigationViewOptions.builder();
    options.navigationListener(this);
    if (customProgressChangeListener != null) {
      options.progressChangeListener(customProgressChangeListener);
    }
    if (customMilestoneEventListener != null) {
      options.milestoneEventListener(customMilestoneEventListener);
    }
    if (customRouteListener != null) {
      options.routeListener(customRouteListener);
    }
    extractRoute(options);
    extractConfiguration(options);
    options.navigationOptions(new MapLibreNavigationOptions());
    navigationView.startNavigation(options.build());
    if (customNavigationListener != null) {
      customNavigationListener.onNavigationRunning();
    }
  }

  @Override
  public void onCancelNavigation() {
    if (customNavigationListener != null) {
      customNavigationListener.onCancelNavigation();
    }
    finishNavigation();
  }

  @Override
  public void onNavigationFinished() {
    if (customNavigationListener != null) {
      customNavigationListener.onNavigationFinished();
    }
    finishNavigation();
  }

  @Override
  public void onNavigationRunning() {
    // Intentionally empty
  }

  private void initialize() {
    Parcelable position = getIntent().getParcelableExtra(NavigationConstants.NAVIGATION_VIEW_INITIAL_MAP_POSITION);
    if (position != null) {
      navigationView.initialize(this, (CameraPosition) position);
    } else {
      navigationView.initialize(this);
    }
  }

  private void extractRoute(NavigationViewOptions.Builder options) {
    DirectionsRoute route = NavigationLauncher.extractRoute(this);
    options.directionsRoute(route);
  }

  private void extractConfiguration(NavigationViewOptions.Builder options) {
    SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(this);
    options.shouldSimulateRoute(preferences.getBoolean(NavigationConstants.NAVIGATION_VIEW_SIMULATE_ROUTE, false));
  }

  private void finishNavigation() {
    clearCustomListeners();
    NavigationLauncher.cleanUpPreferences(this);
    finish();
  }
}
