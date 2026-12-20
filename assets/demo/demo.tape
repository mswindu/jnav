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

Type "# An internal library, no sources. What is in it?"
Enter
Type "jnav lookup billing-client"
Enter
Sleep 5s
Type "# How do I charge a customer?"
Enter
Type "jnav lookup BillingClient.charge"
Enter
Sleep 7s
Hide
Type "clear"
Enter
Show

Type "# And a Spring method, in the version of this project?"
Enter
Type `jnav lookup "RestClient.create(String)" | head -14`
Enter
Sleep 6s
