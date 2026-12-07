FROM postgres:19

COPY --chown=postgres:postgres migrations/*.sql /docker-entrypoint-initdb.d/

USER postgres
