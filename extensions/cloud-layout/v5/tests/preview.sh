set -e
mkdir -p testout
java -m jdk.compiler/com.sun.tools.javac.Main -cp "$(echo UniTrading/app/*.jar|tr ' ' ':')" -d testout v5/tests/Preview.java
java -Djava.awt.headless=true -cp 'testout:UniTrading/app/*' com.unitrading.license.Preview
