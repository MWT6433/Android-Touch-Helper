package com.zfdang.touchhelper;

import java.util.Set;

/** The formal guard and the disposable fixture allowlist are independent capabilities. */
enum GuardMode {
    LEGACY(false,false,false),
    FIXTURE(true,false,true),
    PRODUCTION(true,true,false),
    PRODUCTION_FIXTURE(true,true,true);

    static final String FIXTURE_PACKAGE="com.zfdang.touchhelper.m0fixture";
    final boolean guarded, productionPolicy, fixtureOnly;
    GuardMode(boolean guarded,boolean productionPolicy,boolean fixtureOnly) {
        this.guarded=guarded;this.productionPolicy=productionPolicy;this.fixtureOnly=fixtureOnly;
    }
    static GuardMode configured() {
        if(BuildConfig.M63_PRODUCTION_GUARD)
            return BuildConfig.FIXTURE_ONLY_MODE?PRODUCTION_FIXTURE:PRODUCTION;
        return BuildConfig.GUARDED_SCAN_ENABLED?FIXTURE:LEGACY;
    }

    /** Explicit custom rules never override the user's allow/whitelist boundary. */
    boolean allows(String pkg,String self,Set<String> targets,Set<String> whitelist,Set<String> ime) {
        if(pkg==null||pkg.isEmpty()||pkg.equals(self)||pkg.equals("android")
                ||pkg.equals("com.android.settings")||pkg.equals("com.android.systemui"))return false;
        // Co-installed fork and upstream must not target one another's settings UI.
        if(productionPolicy&&(pkg.equals("com.zfdang.touchhelper")||pkg.equals("com.mwt6433.touchhelper")))return false;
        if(fixtureOnly&&!FIXTURE_PACKAGE.equals(pkg))return false;
        return targets.contains(pkg)&&!whitelist.contains(pkg)&&!ime.contains(pkg);
    }

    static boolean explicitPositionScope(PackagePositionDescription p,String pkg,String activity) {
        return p!=null&&pkg!=null&&activity!=null&&!activity.isEmpty()
                &&pkg.equals(p.packageName)&&activity.equals(p.activityName);
    }
}
