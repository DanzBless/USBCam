Set fso = CreateObject("Scripting.FileSystemObject")
Set sh = CreateObject("WScript.Shell")
pcDir = fso.GetParentFolderName(WScript.ScriptFullName)
venvPyw = fso.BuildPath(fso.GetParentFolderName(pcDir), ".venv\Scripts\pythonw.exe")
sh.CurrentDirectory = pcDir
If fso.FileExists(venvPyw) Then
    sh.Run """" & venvPyw & """ receiver.py", 0, False
Else
    sh.Run "pythonw receiver.py", 0, False
End If
