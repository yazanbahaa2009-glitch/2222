package com.lab.permsandbox

/**
 * Name holder for the launcher activity-alias declared in AndroidManifest.xml:
 *
 *   <activity-alias
 *       android:name=".LauncherAlias"
 *       android:targetActivity=".PermissionsGateActivity" ... />
 *
 * The alias itself has no implementation class (it redirects to
 * PermissionsGateActivity). This object only provides a type-safe component
 * name for PackageManager.setComponentEnabledSetting() calls that hide or
 * restore the launcher icon.
 */
object LauncherAlias
