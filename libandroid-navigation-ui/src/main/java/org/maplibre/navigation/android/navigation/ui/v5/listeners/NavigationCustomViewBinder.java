package org.maplibre.navigation.android.navigation.ui.v5.listeners;

import android.view.ViewGroup;
import androidx.lifecycle.LifecycleOwner;

/**
 * Optional interface implemented by custom navigation listeners to bind custom UI views
 * (such as a developer diagnostics overlay) without modifying library internals.
 */
public interface NavigationCustomViewBinder {
    void onBindCustomView(ViewGroup container, LifecycleOwner lifecycleOwner);
}
