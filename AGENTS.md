# NexusDB repository instructions

- Use Java 21 and the Maven Wrapper. Run `mvnw.cmd clean verify` on Windows or `sh mvnw clean verify` on Linux.
- Keep hashing, chunking, manifest models, and storage contracts independent of Spring.
- Test filesystem behavior with isolated temporary directories.
- Preserve manifest compatibility and document format or publication changes in an ADR.
- Keep M1 local. Introduce network services only in an authorized milestone.
- Leave commits and pushes to explicit user authorization.
