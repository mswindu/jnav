# The GIF of the READMEs: what agents ask jnav most, before they write code. How to record it: see Dockerfile.
Output demo.gif
Set Shell bash
Set FontSize 20
Set Width 1280
Set Height 600
Set Padding 24
Set Theme "Catppuccin Mocha"
Set TypingSpeed 40ms
Set Framerate 12

Hide
Type "cd /shop && export PS1='$ ' && clear"
Enter
Sleep 500ms
Show

Type "# Which methods does this builder really have?"
Enter
Type "jnav lookup RestClient.Builder | head -13"
Enter
Sleep 5s
Hide
Type "clear"
Enter
Show

Type "# What does this one do, in the version my project uses?"
Enter
Type `jnav lookup "RestClient.create(String)"`
Enter
Sleep 6s
Hide
Type "clear"
Enter
Show

Type "# May I use this JDK method here?"
Enter
Type "jnav lookup List.reversed | head -5"
Enter
Sleep 5s
