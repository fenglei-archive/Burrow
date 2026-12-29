Unicode true
Name "burrowin"
Caption "burrowin"
OutFile "..\..\build\launcher\burrowin.exe"
SilentInstall silent
AutoCloseWindow true
RequestExecutionLevel user
Icon "..\..\assets\icons\burrowin.ico"
Section
  Exec '"$EXEDIR\jre\bin\javaw.exe" -Xmx512m -Dfile.encoding=UTF-8 -jar "$EXEDIR\burrowin.jar"'
SectionEnd
