#!/bin/bash
# Runs PanelTest on a computer: a fake game process and a fake pm, the real Panel and Dumper code.
# Needs Linux, root, gcc, a JDK and Maven. Extra arguments go to mvn.
set -e
cd "$(dirname "$0")"
W=$(mktemp -d)
mkdir -p "$W/libs" "$W/classes" "$W/bin" "$W/out"
while read -r file soname; do
    gcc -shared -fPIC -Wl,-soname,"$soname" -o "$W/libs/$file" ../fake_lib.c
done <<'LIBS'
libil2cpp.so libil2cpp.so
hidden.bin libUnreal.so
evil.bin ../../../evil.so
LIBS
gcc -O1 -o "$W/game" ../game.c -ldl
javac -d "$W/classes" -sourcepath ../../src ../../src/Dumper.java
python3 -c "import zipfile,struct,sys; zipfile.ZipFile(sys.argv[1],'w').writestr('assets/bin/Data/Managed/Metadata/global-metadata.dat', struct.pack('<II',0xFAB11BAF,31)+bytes(100))" "$W/base.apk"
cat > "$W/bin/pm" <<PM
#!/bin/sh
case "\$1 \$2" in
    "list packages") echo package:com.test.game; echo package:com.example.notrunning ;;
    "path com.test.game") echo package:$W/base.apk ;;
esac
PM
chmod +x "$W/bin/pm"
(cd "$W" && exec -a com.test.game "$W/game" "$W/libs" > game.txt) &
GAME=$!
trap 'kill $GAME 2>/dev/null; rm -rf "$W"' EXIT
sleep 1
kill -0 $GAME || { echo "fake game did not start"; exit 1; }
# Maven cannot read the classes inside AndroidX .aar files, so unpack them first.
mvn -B -q dependency:resolve "$@" >/dev/null
EXTRA=
while read -r aar; do
    jar="$W/$(basename "$aar" .aar).jar"
    unzip -p "$aar" classes.jar > "$jar"
    EXTRA="$EXTRA$jar,"
done < <(find "$HOME/.m2/repository/androidx" -name '*.aar')
TEST_CLASSES="$W/classes" TEST_PM="$W/bin/pm" TEST_OUT="$W/out" \
    mvn -B -q test -Dmaven.test.additionalClasspath="$EXTRA" "$@"
