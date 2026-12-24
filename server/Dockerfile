FROM golang:1.25-alpine AS build
WORKDIR /src
COPY go.mod *.go index.html ./
RUN go vet ./... && go test ./... && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /cassetto .

# Converte documenti, fogli e immagini particolari per l'anteprima (office.go)
FROM debian:trixie-slim AS office
RUN apt-get update && apt-get install -y --no-install-recommends \
      libreoffice-writer-nogui libreoffice-calc-nogui libreoffice-impress-nogui \
      imagemagick libmagickcore-7.q16-10-extra sndfile-programs \
      fonts-liberation fonts-crosextra-carlito fonts-crosextra-caladea \
    && rm -rf /var/lib/apt/lists/*
COPY fonts.conf /etc/fonts/local.conf
ENV HOME=/tmp LC_ALL=it_IT.UTF-8
COPY --from=build /cassetto /cassetto
USER nobody
ENTRYPOINT ["/cassetto", "office"]

FROM scratch AS server
COPY --from=build /cassetto /cassetto
EXPOSE 8098
ENTRYPOINT ["/cassetto"]
