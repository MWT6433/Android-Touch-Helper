package android.graphics;
// Host oracle only: minimal value type used by PackageWidgetDescription/SkipAdRules.
// Never compiled into the Android application.
public final class Rect {
    public int left, top, right, bottom;
    public Rect() {}
    public Rect(int l, int t, int r, int b) { left=l; top=t; right=r; bottom=b; }
    public Rect(Rect r) { this(r.left, r.top, r.right, r.bottom); }
}
