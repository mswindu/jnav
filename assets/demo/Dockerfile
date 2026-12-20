# Records assets/demo.gif with VHS (https://github.com/charmbracelet/vhs). From the repository root:
#   docker build -t jnav-demo assets/demo
#   docker run --rm -v "${PWD}/assets:/vhs" jnav-demo demo/demo.tape
FROM maven:3.9-eclipse-temurin-25 AS java
FROM node:24-slim AS node
FROM ghcr.io/charmbracelet/vhs
COPY --from=java /opt/java/openjdk /opt/java/openjdk
COPY --from=java /usr/share/maven /usr/share/maven
COPY --from=node /usr/local /usr/local
ENV JAVA_HOME=/opt/java/openjdk
ENV PATH=/opt/java/openjdk/bin:/usr/share/maven/bin:$PATH
RUN npm install -g @mswindu/jnav@latest
COPY billing-client /billing-client
RUN cd /billing-client && mvn -q install && rm -r /billing-client
COPY shop /shop
# Everything is downloaded and resolved here, so the recording has no pauses.
RUN cd /shop && mvn -q compile && jnav trust . && jnav status && jnav lookup RestClient > /dev/null
