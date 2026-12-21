set -e
mkdir -p check5
sed 's|https://unitrading.online|http://127.0.0.1:18749|' v5/Community.java >check5/Community.java
java -m jdk.compiler/com.sun.tools.javac.Main -cp "$(echo UniTrading/app/*.jar|tr ' ' ':')" -d check5 check5/Community.java v5/{Snapshot,Layouts}.java v5/tests/Round.java
export UT_DB=$(mktemp)
python v5/service.py init
printf 'seller1\ttemporary-sample\nseller2\ttemporary-sample\n' | python v5/service.py invite-batch
gunicorn --chdir v5 -b 127.0.0.1:18749 service:app 2>check5/log &
pid=$!
trap 'kill $pid; rm "$UT_DB"' EXIT
sleep 1
java -Xverify:all -cp 'check5:UniTrading/app/*' com.unitrading.license.Round
