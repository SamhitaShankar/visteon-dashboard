package org.maplibre.navigation.android.navigation.ui.v5.listeners;

import android.app.Activity;
import android.content.Context;
import android.view.ViewGroup;
import androidx.lifecycle.LifecycleOwner;
import org.maplibre.navigation.android.navigation.ui.v5.NavigationView;

/**
 * Optional interface implemented by custom navigation listeners to bind custom UI views
 * (such as a developer diagnostics overlay) without modifying library internals.
 */
public interface NavigationCustomViewBinder {
    void onBindCustomView(ViewGroup container, LifecycleOwner lifecycleOwner);
    default void onAttachNavigationView(NavigationView navigationView) {}
    default void onAttachNavigationActivity(Activity activity) {}
    default void onDetachNavigationActivity(Activity activity) {}
    default void onReturnHomeRequested(Context context) {}
}

