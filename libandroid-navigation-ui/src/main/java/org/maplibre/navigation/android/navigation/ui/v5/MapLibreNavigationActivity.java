package org.maplibre.navigation.android.navigation.ui.v5;

import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Parcelable;
import android.preference.PreferenceManager;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;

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
  private static org.maplibre.navigation.core.location.engine.LocationEngine customLocationEngine;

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

  public static void setCustomLocationEngine(org.maplibre.navigation.core.location.engine.LocationEngine engine) {
    customLocationEngine = engine;
  }

  public static void clearCustomListeners() {
    customProgressChangeListener = null;
    customMilestoneEventListener = null;
    customNavigationListener = null;
    customRouteListener = null;
    customLocationEngine = null;
  }

  private NavigationView navigationView;
  private boolean isFinishingSession = false;

  @Override
  protected void onCreate(@Nullable Bundle savedInstanceState) {
    setTheme(androidx.appcompat.R.style.Theme_AppCompat_NoActionBar);
    super.onCreate(savedInstanceState);

    if (NavigationLauncher.extractRoute(this) == null) {
      if (customNavigationListener != null) {
        customNavigationListener.onCancelNavigation();
      }
      finishNavigation();
      return;
    }

    setContentView(R.layout.activity_navigation);
    navigationView = findViewById(R.id.navigationView);
    if (customNavigationListener instanceof NavigationCustomViewBinder) {
      ((NavigationCustomViewBinder) customNavigationListener).onAttachNavigationActivity(this);
    }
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
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    if (navigationView == null && NavigationLauncher.extractRoute(this) == null) {
      finishNavigation();
      return;
    }
    if (customNavigationListener instanceof NavigationCustomViewBinder) {
      ((NavigationCustomViewBinder) customNavigationListener).onAttachNavigationActivity(this);
      if (navigationView != null) {
        ((NavigationCustomViewBinder) customNavigationListener).onAttachNavigationView(navigationView);
      }
    }
  }

  @Override
  public void onStart() {
    super.onStart();
    if (navigationView != null) {
      navigationView.onStart();
    }
  }

  @Override
  public void onResume() {
    super.onResume();
    if (navigationView != null) {
      navigationView.onResume();
    }
  }

  @Override
  public void onLowMemory() {
    super.onLowMemory();
    if (navigationView != null) {
      navigationView.onLowMemory();
    }
  }

  @Override
  public void onBackPressed() {
    if (navigationView != null && navigationView.onBackPressed()) {
      return;
    }
    if (getSupportFragmentManager().getBackStackEntryCount() > 0) {
      super.onBackPressed();
      return;
    }
    if (customNavigationListener instanceof NavigationCustomViewBinder) {
      ((NavigationCustomViewBinder) customNavigationListener).onReturnHomeRequested(this);
      return;
    }
    super.onBackPressed();
  }

  @Override
  protected void onSaveInstanceState(Bundle outState) {
    if (navigationView != null) {
      navigationView.onSaveInstanceState(outState);
    }
    super.onSaveInstanceState(outState);
  }

  @Override
  protected void onRestoreInstanceState(Bundle savedInstanceState) {
    super.onRestoreInstanceState(savedInstanceState);
    if (navigationView != null) {
      navigationView.onRestoreInstanceState(savedInstanceState);
    }
  }

  @Override
  public void onPause() {
    super.onPause();
    if (navigationView != null) {
      navigationView.onPause();
    }
  }

  @Override
  public void onStop() {
    super.onStop();
    if (navigationView != null) {
      navigationView.onStop();
    }
  }

  @Override
  protected void onDestroy() {
    super.onDestroy();
    if (!isChangingConfigurations() && customNavigationListener instanceof NavigationCustomViewBinder) {
      ((NavigationCustomViewBinder) customNavigationListener).onDetachNavigationActivity(this);
    }
    if (navigationView != null) {
      navigationView.onDestroy();
    }
  }

  @Override
  public void onNavigationReady(boolean isRunning) {
    if (navigationView == null) {
      return;
    }
    DirectionsRoute route = NavigationLauncher.extractRoute(this);
    if (route == null) {
      finishNavigation();
      return;
    }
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
    if (customLocationEngine != null) {
      options.locationEngine(customLocationEngine);
    }
    options.directionsRoute(route);
    extractConfiguration(options);
    options.navigationOptions(new MapLibreNavigationOptions());
    navigationView.startNavigation(options.build());
    if (customNavigationListener != null) {
      customNavigationListener.onNavigationRunning();
    }
  }

  @Override
  public void onCancelNavigation() {
    if (isFinishingSession) {
      return;
    }
    isFinishingSession = true;
    if (navigationView != null) {
      navigationView.stopNavigation();
    }
    if (customNavigationListener != null) {
      customNavigationListener.onCancelNavigation();
    }
    finishNavigation();
  }

  @Override
  public void onNavigationFinished() {
    if (isFinishingSession) {
      return;
    }
    isFinishingSession = true;
    if (navigationView != null) {
      navigationView.stopNavigation();
    }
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
