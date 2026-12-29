# Keep Android components referenced in AndroidManifest.xml and XML layouts
-keep public class cn.xtu.netguard.** extends android.app.Activity
-keep public class cn.xtu.netguard.** extends android.app.Service
-keep public class cn.xtu.netguard.** extends android.content.BroadcastReceiver
-keep public class cn.xtu.netguard.** extends android.service.quicksettings.TileService
-keep public class cn.xtu.netguard.** extends android.appwidget.AppWidgetProvider
-keep public class cn.xtu.netguard.** extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
# Keep HandoverMode enum names used in cross-platform XTUNG1 config sync (valueOf / name)
-keep enum cn.xtu.netguard.core.model.HandoverMode { *; }
