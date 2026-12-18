set -e
mkdir -p testout
java -m jdk.compiler/com.sun.tools.javac.Main -cp "$(echo UniTrading/app/*.jar|tr ' ' ':')" -d testout v5/tests/VerifyLive.java
timeout 15 java -Xverify:all -cp 'testout:UniTrading/app/*' com.unitrading.license.VerifyLive
