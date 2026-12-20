# The GIF of the READMEs. How to record it: see Dockerfile.
Output demo.gif
Set Shell bash
Set FontSize 20
Set Width 1280
Set Height 560
Set Padding 24
Set Theme "Catppuccin Mocha"
Set TypingSpeed 45ms
Set Framerate 12

Hide
Type "cd /shop && export PS1='$ ' && clear"
Enter
Sleep 500ms
Show

Type "# The agent wrote RestClient.builder().baseUri(...) from memory"
Enter
Type "mvn -q compile 2>&1 | head -4"
Enter
Sleep 4s
Type "mvn -q compile 2>&1 | jnav explain-error"
Enter
Sleep 6s
Type "sed -i 's/baseUri/baseUrl/' src/main/java/shop/Orders.java"
Enter
Type "mvn -q compile && echo It compiles."
Enter
Sleep 4s
