set -e
source ./env
unzip -p *Replay*.zip "$J" > "$J"
exp=--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED
mkdir -p out5
java -m jdk.compiler/com.sun.tools.javac.Main "$exp" -encoding UTF-8 -cp "$(echo UniTrading/app/*.jar|tr ' ' ':')" -d out5 v5/*.java
for k in MainKt ui/DesktopWorkspaceKt ui/TradingScreenKt ui/SettingsPageKt 'ui/ComposableSingletons$ChartSplitWorkspaceKt' app/TradingRuntime; do
 P=com/unitrading/$k.class
 mkdir -p "out5/$(dirname "$P")"
 unzip -p "$J" "$P" > "out5/$P"
 java "$exp" -cp out5 Insert "out5/$P"
done
(cd out5 && zip -q "../$J" -r com)
# The Replay v3 binary predates the alert reorder in ChartOverlay.kt.
P=com/unitrading/chart/ChartOverlayKt.class
mkdir -p out5/com/unitrading/chart
unzip -p "$J" "$P" > "out5/$P"
java "$exp" -cp out5 Order "out5/$P"
(cd out5 && zip -q "../$J" "$P")
