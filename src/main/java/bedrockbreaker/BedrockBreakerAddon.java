package bedrockbreaker;

import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.world.item.Items;

public class BedrockBreakerAddon extends MeteorAddon {
    public static final Category CATEGORY = new Category("Bedrock Breaker", Items.PISTON::getDefaultInstance);

    @Override
    public void onInitialize() {
        Modules.get().add(new BedrockBreaker());
    }

    @Override
    public void onRegisterCategories() {
        Modules.registerCategory(CATEGORY);
    }

    @Override
    public String getPackage() {
        return "bedrockbreaker";
    }
}
