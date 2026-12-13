import os
from openai import OpenAI

client = OpenAI(
    base_url="http://localhost:8080/v1",   # LLMux instead of api.openai.com
    api_key=os.environ["LLMUX_KEY"],             # Sprint 2: a real sk-llmux- key
)

response = client.chat.completions.create(
    model="llama3.2:1b",
    messages=[
        {"role": "system", "content": "You are a concise assistant."},
        {"role": "user", "content": "In one sentence, what is an API gateway?"},
    ],
)

print("Answer:", response.choices[0].message.content)
print("Model:", response.model)
print("Tokens:", response.usage.prompt_tokens, "in,",
      response.usage.completion_tokens, "out")