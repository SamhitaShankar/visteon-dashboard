package org.maplibre.navigation.android.example;

import android.app.Application;

import org.maplibre.android.BuildConfig;
import org.maplibre.android.MapLibre;
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator;
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences;

import timber.log.Timber;

public class NavigationApplication extends Application {

  @Override
  public void onCreate() {
    super.onCreate();

    if (BuildConfig.DEBUG) {
      Timber.plant(new Timber.DebugTree());
    }

    VisteonAppPreferences.INSTANCE.init(this);
    MapLibre.getInstance(getApplicationContext());
    VisteonCommCoordinator.INSTANCE.init(this);
  }

}
