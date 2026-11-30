package io.github.tootertutor.ModularPacks;

import org.bukkit.Bukkit;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.java.JavaPlugin;

import io.github.tootertutor.ModularPacks.api.ModularPacksAPI;
import io.github.tootertutor.ModularPacks.api.modules.ModuleFactory;
import io.github.tootertutor.ModularPacks.commands.CommandRouter;
import io.github.tootertutor.ModularPacks.commands.sub.GiveSubcommand;
import io.github.tootertutor.ModularPacks.commands.sub.ListSubcommand;
import io.github.tootertutor.ModularPacks.commands.sub.OpenSubcommand;
import io.github.tootertutor.ModularPacks.commands.sub.RecipeSubcommand;
import io.github.tootertutor.ModularPacks.commands.sub.RecoverSubcommand;
import io.github.tootertutor.ModularPacks.commands.sub.RefreshSkullsSubcommand;
import io.github.tootertutor.ModularPacks.commands.sub.ReloadSubcommand;
import io.github.tootertutor.ModularPacks.commands.sub.SetTypeSubcommand;
import io.github.tootertutor.ModularPacks.config.ConfigManager;
import io.github.tootertutor.ModularPacks.config.LangManager;
import io.github.tootertutor.ModularPacks.data.SQLiteBackpackRepository;
import io.github.tootertutor.ModularPacks.gui.BackpackMenuRenderer;
import io.github.tootertutor.ModularPacks.gui.ScreenRouter;
import io.github.tootertutor.ModularPacks.item.Keys;
import io.github.tootertutor.ModularPacks.listeners.backpack.AdminBackpackListMenuListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.BackpackEverlastingListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.BackpackMenuListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.BackpackPlacementListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.BackpackUseListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.ClickDebugListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.PlacedBackpackBreakListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.PlacedBackpackChunkLoadListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.PlacedBackpackInteractListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.PlacedBackpackPhysicsListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.PreventNestingListener;
import io.github.tootertutor.ModularPacks.listeners.backpack.RecipePreviewListener;
import io.github.tootertutor.ModularPacks.listeners.module.AnvilModuleListener;
import io.github.tootertutor.ModularPacks.listeners.module.CraftingModuleListener;
import io.github.tootertutor.ModularPacks.listeners.module.FurnaceModuleListener;
import io.github.tootertutor.ModularPacks.listeners.module.ModuleFilterScreenListener;
import io.github.tootertutor.ModularPacks.listeners.module.ModuleRecipeListener;
import io.github.tootertutor.ModularPacks.listeners.module.PreventModulePlacementListener;
import io.github.tootertutor.ModularPacks.listeners.module.PreventModuleUseListener;
import io.github.tootertutor.ModularPacks.listeners.module.PumpSettingsListener;
import io.github.tootertutor.ModularPacks.listeners.module.RestockModuleListener;
import io.github.tootertutor.ModularPacks.listeners.module.SmithingModuleListener;
import io.github.tootertutor.ModularPacks.listeners.module.StonecutterModuleListener;
import io.github.tootertutor.ModularPacks.model.ModelManager;
import io.github.tootertutor.ModularPacks.modules.ModuleEngineService;
import io.github.tootertutor.ModularPacks.modules.policy.ModulePolicyService;
import io.github.tootertutor.ModularPacks.modules.quiver.QuiverService;
import io.github.tootertutor.ModularPacks.recipes.RecipeManager;
import io.github.tootertutor.ModularPacks.resource.ResourcePackService;
import io.github.tootertutor.ModularPacks.storage.BackpackStorageService;
import io.github.tootertutor.ModularPacks.storage.StackCapacityService;
import io.github.tootertutor.ModularPacks.update.UpdateCheckerService;

public final class ModularPacksPlugin extends JavaPlugin {

    private ConfigManager configManager;
    private LangManager langManager;
    private SQLiteBackpackRepository repository;
    private BackpackMenuListener backpackMenuListener;
    private Keys keys;
    private ModuleEngineService engines;
    private ClickDebugListener clickDebug;
    private RecipeManager recipes;
    private BackpackSessionManager sessions;
    private ModuleFactory moduleFactory;
    private PlacedBackpackManager placedBackpacks;
    private BackpackMenuRenderer backpackMenuRenderer;
    private UpdateCheckerService updateCheckerService;
    private ModelManager modelManager;
    private ModulePolicyService modulePolicyService;
    private BackpackStorageService backpackStorageService;
    private StackCapacityService stackCapacityService;
    private QuiverService quiverService;
    private ResourcePackService resourcePackService;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        saveResource("lang/en_us.yml", false);
        saveResource("backpacks.yml", false);
        saveResource("modules.yml", false);

        // Initialize the public API
        ModularPacksAPI.initialize(this);
        ModularPacksAPI api = ModularPacksAPI.getInstance();
        this.moduleFactory = new ModuleFactory(this, api.getModuleRegistry());

        this.keys = new Keys(this);

        this.configManager = new ConfigManager(this);
        this.configManager.reload();
        this.stackCapacityService = new StackCapacityService(this);
        this.backpackStorageService = new BackpackStorageService(stackCapacityService);
        this.modulePolicyService = new ModulePolicyService(this);

        this.updateCheckerService = new UpdateCheckerService(this);
        this.updateCheckerService.start();

        this.langManager = new LangManager(this);
        this.langManager.reload();

        this.repository = new SQLiteBackpackRepository(this);
        this.repository.init();

        this.resourcePackService = new ResourcePackService(this);
        this.resourcePackService.start();

        this.sessions = new BackpackSessionManager(this);

        this.placedBackpacks = new PlacedBackpackManager(this);
        this.modelManager = new ModelManager(this);
        this.modelManager.start();

        // Create module instances
        ScreenRouter screenRouter = new ScreenRouter(
                this);

        this.engines = new ModuleEngineService(this, screenRouter);
        this.engines.start();

        this.recipes = new RecipeManager(this);
        this.recipes.reload();
        Bukkit.getPluginManager().registerEvents(this.recipes, this);

        this.backpackMenuRenderer = new BackpackMenuRenderer(this);
        this.quiverService = new QuiverService(this);
        this.quiverService.start();
        Bukkit.getPluginManager().registerEvents(this.quiverService, this);
        Bukkit.getPluginManager().registerEvents(this.quiverService.selectionMenu(), this);

        Bukkit.getPluginManager().registerEvents(new BackpackUseListener(this), this);
        this.backpackMenuListener = new BackpackMenuListener(this, backpackMenuRenderer, screenRouter);
        Bukkit.getPluginManager().registerEvents(this.backpackMenuListener, this);
        Bukkit.getPluginManager().registerEvents(new AdminBackpackListMenuListener(this), this);
        Bukkit.getPluginManager().registerEvents(new ModuleRecipeListener(this), this);
        Bukkit.getPluginManager().registerEvents(new ModuleFilterScreenListener(this), this);
        Bukkit.getPluginManager().registerEvents(new RestockModuleListener(this), this);
        Bukkit.getPluginManager().registerEvents(new PreventNestingListener(this), this);
        Bukkit.getPluginManager().registerEvents(new PumpSettingsListener(this), this);
        Bukkit.getPluginManager().registerEvents(new PreventModulePlacementListener(this), this);
        Bukkit.getPluginManager().registerEvents(new PreventModuleUseListener(this), this);
        Bukkit.getPluginManager().registerEvents(new BackpackEverlastingListener(this), this);
        Bukkit.getPluginManager().registerEvents(new BackpackPlacementListener(this), this);
        Bukkit.getPluginManager().registerEvents(new PlacedBackpackInteractListener(this), this);
        Bukkit.getPluginManager().registerEvents(new PlacedBackpackBreakListener(this), this);
        Bukkit.getPluginManager().registerEvents(new PlacedBackpackChunkLoadListener(this), this);
        Bukkit.getPluginManager().registerEvents(new PlacedBackpackPhysicsListener(this), this);
        Bukkit.getPluginManager().registerEvents(new AnvilModuleListener(this, screenRouter.getAnvilModule()), this);
        Bukkit.getPluginManager().registerEvents(new FurnaceModuleListener(this, screenRouter.getFurnaceModule()),
                this);
        Bukkit.getPluginManager().registerEvents(new CraftingModuleListener(this, screenRouter.getCraftingModule()),
                this);
        Bukkit.getPluginManager().registerEvents(new SmithingModuleListener(this, screenRouter.getSmithingModule()),
                this);
        Bukkit.getPluginManager()
                .registerEvents(new StonecutterModuleListener(this, screenRouter.getStonecutterModule()), this);
        Bukkit.getPluginManager().registerEvents(new RecipePreviewListener(), this);
        Bukkit.getPluginManager().registerEvents(modelManager, this);

        if (cfg().debugClickLog()) {
            this.clickDebug = new ClickDebugListener(this);
            this.clickDebug.start();
            Bukkit.getPluginManager().registerEvents(this.clickDebug, this);
            getLogger().warning("Click debug logging is enabled; writing to click-events.log");
        }

        CommandRouter router = new CommandRouter(this);
        router.register(new GiveSubcommand(this));
        router.register(new ListSubcommand(this));
        router.register(new OpenSubcommand(this));
        router.register(new RecoverSubcommand(this));
        router.register(new ReloadSubcommand(this));
        router.register(new SetTypeSubcommand(this));
        router.register(new RefreshSkullsSubcommand(this));
        router.register(new RecipeSubcommand(this));
        getCommand("backpack").setExecutor(router);
        getCommand("backpack").setTabCompleter(router);

        getLogger().info("modularpacks enabled.");

    }

    @Override
    public void onDisable() {
        try {
            if (resourcePackService != null)
                resourcePackService.stop();

            if (quiverService != null)
                quiverService.shutdown();

            if (clickDebug != null)
                clickDebug.stop();

            // remove recipes on disable so reloads don't duplicate
            if (recipes != null)
                recipes.close();

            if (engines != null)
                engines.stop();

            if (placedBackpacks != null)
                placedBackpacks.shutdown();

            if (modelManager != null)
                modelManager.shutdown();

            if (updateCheckerService != null)
                updateCheckerService.stop();
        } finally {
            try {
                if (backpackMenuListener != null)
                    backpackMenuListener.flushPendingSavesOnDisable();
            } finally {
                if (repository != null)
                    repository.close();
            }
        }

        getLogger().info("modularpacks disabled.");
    }

    public ConfigManager cfg() {
        return configManager;
    }

    public LangManager lang() {
        return langManager;
    }

    public SQLiteBackpackRepository repo() {
        return repository;
    }

    public Keys keys() {
        return keys;
    }

    public RecipeManager recipes() {
        return recipes;
    }

    public BackpackSessionManager sessions() {
        return sessions;
    }

    public ModuleFactory moduleFactory() {
        return moduleFactory;
    }

    public PlacedBackpackManager placedBackpacks() {
        return placedBackpacks;
    }

    public BackpackMenuRenderer getBackpackMenuRenderer() {
        return backpackMenuRenderer;
    }

    public ModuleEngineService engines() {
        return engines;
    }

    public ModelManager modelManager() {
        return modelManager;
    }

    public ModulePolicyService modulePolicy() {
        return modulePolicyService;
    }

    public BackpackStorageService backpackStorage() {
        return backpackStorageService;
    }

    public StackCapacityService stackCapacity() {
        return stackCapacityService;
    }

    public QuiverService quiver() {
        return quiverService;
    }

    public ResourcePackService resourcePacks() {
        return resourcePackService;
    }

    public void reloadAll() {
        cfg().reload();
        lang().reload();
        if (recipes != null)
            recipes.reload();

        boolean wantClickLog = cfg().debugClickLog();
        if (wantClickLog && clickDebug == null) {
            this.clickDebug = new ClickDebugListener(this);
            this.clickDebug.start();
            Bukkit.getPluginManager().registerEvents(this.clickDebug, this);
            getLogger().warning("Click debug logging is enabled; writing to click-events.log");
        } else if (!wantClickLog && clickDebug != null) {
            HandlerList.unregisterAll(clickDebug);
            clickDebug.stop();
            clickDebug = null;
        }

        refreshUpdateChecker();
        refreshResourcePacks();
    }

    public void refreshUpdateChecker() {
        if (updateCheckerService == null) {
            updateCheckerService = new UpdateCheckerService(this);
        }
        updateCheckerService.start();
    }

    public void refreshResourcePacks() {
        if (resourcePackService == null) {
            resourcePackService = new ResourcePackService(this);
        }
        resourcePackService.start();
    }

}
