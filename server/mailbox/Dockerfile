FROM python:3.14-slim
RUN useradd --system --uid 10001 --no-create-home --shell /usr/sbin/nologin deck
COPY server.py /app/server.py
ENV DECK_HOST=0.0.0.0 DECK_PORT=7420 DECK_DATA=/data PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
USER deck
EXPOSE 7420
CMD ["python3", "/app/server.py"]
