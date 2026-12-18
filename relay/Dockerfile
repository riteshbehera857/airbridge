# syntax=docker/dockerfile:1

FROM golang:1.25-alpine AS build
WORKDIR /src
COPY go.mod ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/relay .

FROM scratch
COPY --from=build /out/relay /relay
USER 65532:65532
EXPOSE 8787
ENTRYPOINT ["/relay"]
