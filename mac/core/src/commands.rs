//! The slash commands agy 1.5.20 ships with, for the phone's `/` list.
//!
//! Typing `/` in agy's input box opens a dropdown of commands. This is the
//! built-in part of it, in agy's order, read off a recording of agy 1.5.20
//! at 120 columns. agy lists the user's own skills and commands in the same
//! dropdown; those are left out on purpose, and the phone never learns them.
//!
//! A few descriptions ran past the right edge and agy cut them with `...`;
//! they end at the last complete phrase here. The table ships with the Mac
//! helper, so updating the helper updates the list.

use crate::protocol::SlashCommand;

/// `(name, aliases, description)`, without slashes.
const AGY_1_5_20: &[(&str, &[&str], &str)] = &[
    ("add-dir", &[], "Add a directory to the workspace"),
    ("agents", &[], "List available custom agents"),
    ("artifact", &[], "View and review artifacts"),
    (
        "btw",
        &[],
        "Ask a side question without interrupting the current task",
    ),
    ("changelog", &[], "Show release notes and changes"),
    ("clear", &["new"], "Clear conversation and start a new one"),
    (
        "codesearch",
        &["cs"],
        "Search code in the workspace (usage: /codesearch <query>)",
    ),
    ("config", &["settings"], "Open settings panel"),
    ("context", &[], "Visualize current context usage"),
    (
        "copy",
        &[],
        "Copy the last planner response to the clipboard, or the n-th with '/copy n'",
    ),
    (
        "credits",
        &[],
        "Show remaining G1 credits and purchase link",
    ),
    ("diff", &[], "View uncommitted changes and per-turn diffs"),
    ("effort", &[], "Set the reasoning effort"),
    ("exit", &["quit"], "Exit the CLI"),
    (
        "feedback",
        &[],
        "Submit qualitative feedback to improve the agent",
    ),
    (
        "fork",
        &["branch"],
        "Create a branch of the current conversation at this point",
    ),
    ("help", &[], "Show available commands and keybindings"),
    ("hooks", &[], "Manage hook configurations for tool events"),
    ("keybindings", &[], "Set custom keybindings"),
    ("logout", &[], "Log out"),
    ("mcp", &[], "Manage MCP servers"),
    (
        "model",
        &[],
        "Set a model, or run a single prompt on another model",
    ),
    ("open", &[], "Open a file or view opened/edited files"),
    ("permissions", &[], "Manage tool permissions"),
    (
        "plugin",
        &[],
        "Manage, discover, install, uninstall, enable, and disable plugins",
    ),
    ("projects", &[], "Create and edit projects"),
    ("record", &[], "Dictate a prompt using your microphone"),
    (
        "remote-control",
        &[],
        "Turn on remote control for this session (off to disable)",
    ),
    ("rename", &[], "Rename the current conversation"),
    (
        "resume",
        &["switch"],
        "Browse and resume past conversations",
    ),
    (
        "rewind",
        &["undo"],
        "Rewind conversation to a previous message",
    ),
    ("skills", &[], "List available skills"),
    ("statusline", &[], "Toggle the statusline"),
    ("tasks", &[], "View background tasks"),
    (
        "thinking",
        &[],
        "Toggle streaming the model's full thinking in the transcript",
    ),
    ("title", &[], "Toggle custom terminal window title"),
    ("usage", &["quota"], "View model quota usage"),
    (
        "voice",
        &[],
        "Dictate a prompt or talk with the agent by voice",
    ),
    (
        "goal",
        &[],
        "Run until the specified goal is completely finished.",
    ),
    (
        "compact",
        &[],
        "Compact the conversation now (summarize history to free up the context window).",
    ),
    (
        "schedule",
        &[],
        "Run an instruction on a recurring schedule or as a one-time timer.",
    ),
    ("browser", &[], "Invoke a browser agent for web tasks."),
    ("plan", &[], "Plan carefully before executing a task."),
    (
        "teamwork",
        &[],
        "Invoke a team of agents to autonomously tackle large projects.",
    ),
    (
        "learn",
        &[],
        "Reflect on recent successes or corrections to capture reusable skills or rules.",
    ),
    (
        "boost",
        &[],
        "Invoke the Boost multi-agent orchestrator for complex tasks.",
    ),
    (
        "agy-customizations",
        &[],
        "Guide and reference for the Antigravity Customization System",
    ),
    (
        "antigravity-guide",
        &[],
        "Guide, quick reference and sitemap for Google Antigravity",
    ),
    (
        "run-workflow",
        &[],
        "How to write and run a dynamic workflow script with the run_workflow tool",
    ),
    (
        "swarm",
        &[],
        "Run a swarm: several agents working in parallel on one task (preview, quota heavy)",
    ),
];

/// The agy version the table was read from.
pub const AGY_VERSION: &str = "1.5.20";

/// agy's built-in slash commands, in agy's order.
pub fn builtin() -> Vec<SlashCommand> {
    AGY_1_5_20
        .iter()
        .map(|(name, aliases, description)| SlashCommand {
            name: name.to_string(),
            aliases: aliases.iter().map(|a| a.to_string()).collect(),
            description: description.to_string(),
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_table_is_agy_1_5_20s_built_in_list() {
        let all = builtin();
        assert_eq!(all.len(), 50);
        assert_eq!(all[0].name, "add-dir");
        assert_eq!(all.last().unwrap().name, "swarm");
        let usage = all.iter().find(|c| c.name == "usage").unwrap();
        assert_eq!(usage.aliases, ["quota"]);
        assert_eq!(usage.description, "View model quota usage");
        let mut names: Vec<&str> = all
            .iter()
            .flat_map(|c| std::iter::once(&c.name).chain(&c.aliases))
            .map(String::as_str)
            .collect();
        for n in &names {
            assert!(
                !n.is_empty()
                    && n.chars()
                        .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-'),
                "{n}"
            );
        }
        names.sort();
        let before = names.len();
        names.dedup();
        assert_eq!(names.len(), before, "names and aliases are unique");
        for c in &all {
            // No description agy cut at the right edge.
            assert!(!c.description.ends_with("..."), "{}", c.name);
            assert!(!c.description.is_empty() && c.description.len() < 100);
        }
    }
}
