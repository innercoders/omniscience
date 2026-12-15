# parser
Replay parse server generating logs from replay files

Quickstart
----
* Requires Java 21 or newer to build and to run (the replay reader is clarity 5)
* Run the Java project (it'll start a webserver on port 5600)
* Or build manually with `mvn install`
* Run manually with `java -jar target/stats-0.1.0.jar`
* POST a .dem replay file to the server
* The parser returns line-delimited JSON in the HTTP response

Checking a build against a replay
----
`scripts/check-replay.sh <replay.dem>` parses one replay with the built jar (or the parser at
`PARSER_URL`) and fails unless the parser reaches the end of the replay and the processors build a
complete blob. Run it on a replay of the current Dota build after upgrading clarity and after a Dota
patch: a clarity that does not know the build stops partway through and no blob comes out.
