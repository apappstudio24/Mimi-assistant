package com.mimi.assistant.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.mimi.assistant.R
import com.mimi.assistant.data.ChatMessage
import com.mimi.assistant.data.Sender

class ChatAdapter : RecyclerView.Adapter<ChatAdapter.MessageVH>() {

    companion object {
        private const val TYPE_USER = 1
        private const val TYPE_MIMI = 2
        private const val TYPE_SYSTEM = 3
    }

    private val items = mutableListOf<ChatMessage>()

    fun submitAll(messages: List<ChatMessage>) {
        items.clear()
        items.addAll(messages)
        notifyDataSetChanged()
    }

    fun addMessage(message: ChatMessage) {
        items.add(message)
        notifyItemInserted(items.lastIndex)
    }

    override fun getItemViewType(position: Int): Int = when (items[position].sender) {
        Sender.USER -> TYPE_USER
        Sender.MIMI -> TYPE_MIMI
        Sender.SYSTEM -> TYPE_SYSTEM
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageVH {
        val layout = when (viewType) {
            TYPE_USER -> R.layout.item_chat_user
            TYPE_MIMI -> R.layout.item_chat_mimi
            else -> R.layout.item_chat_system
        }
        val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        return MessageVH(view)
    }

    override fun onBindViewHolder(holder: MessageVH, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    class MessageVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val txtMessage: TextView = itemView.findViewById(R.id.txtMessage)
        fun bind(msg: ChatMessage) {
            txtMessage.text = msg.text
        }
    }
}
