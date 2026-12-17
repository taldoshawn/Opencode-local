type Message = { role: string, content: readonly { type: string, text?: string }[] }

export function communicationReminder(messages: readonly Message[]): string | undefined {
  let tools = 0
  for (let i = messages.length - 1; i >= Math.max(0, messages.length - 64); i--) {
    const message = messages[i]
    if (message.role === "user") break
    if (message.role !== "assistant") continue
    for (let j = message.content.length - 1; j >= 0; j--) {
      const part = message.content[j]
      if (part.type === "text" && part.text?.trim()) return tools >= 7 ? reminder : undefined
      if (part.type === "tool-call") tools++
    }
  }
  return tools >= 7 ? reminder : undefined
}
const reminder = "Há várias chamadas de ferramenta desde a última comunicação. Na próxima resposta, informe ao usuário uma descoberta ou resultado verificável, a decisão e o próximo passo, no idioma solicitado. Continue o trabalho autorizado após a atualização. Não invente resultados, percentuais ou raciocínio privado; não faça outra requisição apenas para comunicar progresso."
